package com.traya.intelligence.correlation;

import com.traya.intelligence.correlation.SampleConversion.Value;
import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.WindowSample;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.stereotype.Component;

/**
 * Computes robust z-scores from the detector windows the stream-processor
 * maintains (layout in {@link DetectorWindows}).
 * Baseline = samples before onset; window = samples from onset to now.
 */
@Component
class RedisSeriesStatsSource implements SeriesStatsSource {

    private static final int MIN_BASELINE_SAMPLES = 10;
    private static final int MIN_WINDOW_SAMPLES = 3;
    // ten samples of a series reported every second are ten seconds, too short to know what is normal
    private static final long MIN_BASELINE_MILLIS = 5 * 60_000;
    /** How far back a series too slow to fill its baseline within the lookback may reach. */
    static final long SPARSE_REACH_MILLIS = 30 * 60_000;

    // bounds how much one reply holds in memory
    private static final int SERIES_PER_READ = 200;

    private record Series(String service, String id, long newestMillis) {}

    private final StringRedisTemplate redis;
    private final DetectorWindowReader reader;

    RedisSeriesStatsSource(StringRedisTemplate redis) {
        this.redis = redis;
        this.reader = new DetectorWindowReader(redis);
    }

    @Override
    public List<SeriesZ> seriesStats(String tenantId, Set<String> services, long onsetMillis, long lookbackMillis) {
        return stats(tenantId, services, onsetMillis, lookbackMillis, false);
    }

    @Override
    public List<SeriesZ> changes(String tenantId, Set<String> services, long fromMillis, long lookbackMillis) {
        return stats(tenantId, services, fromMillis, lookbackMillis, true);
    }

    private List<SeriesZ> stats(
            String tenantId, Set<String> services, long onsetMillis, long lookbackMillis, boolean locate) {
        List<Series> live = liveSeries(tenantId, List.copyOf(services), onsetMillis);
        List<SeriesZ> stats = new ArrayList<>();
        for (int i = 0; i < live.size(); i += SERIES_PER_READ) {
            List<Series> batch = live.subList(i, Math.min(live.size(), i + SERIES_PER_READ));
            List<Series> sparse = new ArrayList<>();
            var recent = read(tenantId, batch, onsetMillis, onsetMillis - lookbackMillis);
            for (int s = 0; s < batch.size(); s++) {
                if (!addStats(stats, batch.get(s), recent.get(s), onsetMillis, lookbackMillis, locate, false)) {
                    sparse.add(batch.get(s));
                }
            }
            if (!sparse.isEmpty()) {
                var wide = read(
                        tenantId, sparse, onsetMillis, onsetMillis - Math.max(lookbackMillis, SPARSE_REACH_MILLIS));
                for (int s = 0; s < sparse.size(); s++) {
                    addStats(stats, sparse.get(s), wide.get(s), onsetMillis, lookbackMillis, locate, true);
                }
            }
        }
        return stats;
    }

    /** Only series with a sample since onset, so one that stopped reporting costs nothing. */
    private List<Series> liveSeries(String tenantId, List<String> services, long onsetMillis) {
        List<Object> replies = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String service : services) {
                connection
                        .zSetCommands()
                        .zRangeByScoreWithScores(
                                DetectorWindows.seriesKey(tenantId, service).getBytes(StandardCharsets.UTF_8),
                                onsetMillis,
                                Double.POSITIVE_INFINITY);
            }
            return null;
        });
        List<Series> live = new ArrayList<>();
        for (int i = 0; i < services.size(); i++) {
            @SuppressWarnings("unchecked")
            Set<TypedTuple<String>> members = (Set<TypedTuple<String>>) replies.get(i);
            for (TypedTuple<String> member : members) {
                live.add(new Series(
                        services.get(i), member.getValue(), member.getScore().longValue()));
            }
        }
        return live;
    }

    private List<List<WindowSample>> read(String tenantId, List<Series> batch, long onsetMillis, long fromMillis) {
        return reader.read(
                batch.stream()
                        .map(s -> DetectorWindows.chunkKeys(
                                tenantId,
                                s.service(),
                                s.id(),
                                fromMillis,
                                // a sender whose clock runs ahead must not make this range endless
                                Math.min(s.newestMillis(), onsetMillis + DetectorWindows.RETENTION.toMillis())))
                        .toList(),
                onsetMillis);
    }

    /** False when {@code samples} hold too few to be a baseline and more may be found further back. */
    private static boolean addStats(
            List<SeriesZ> stats,
            Series series,
            List<WindowSample> samples,
            long onsetMillis,
            long lookbackMillis,
            boolean locate,
            boolean furthest) {
        List<SeriesZ> found = new ArrayList<>();
        for (var converted : SampleConversion.convert(DetectorWindows.metric(series.id()), samples)
                .entrySet()) {
            List<Value> values = converted.getValue();
            long before = values.stream().filter(v -> v.millis() < onsetMillis).count();
            boolean live = before < values.size();
            if (live && !furthest && Math.min(before, values.size() - MIN_WINDOW_SAMPLES) < MIN_BASELINE_SAMPLES) {
                return false;
            }
            SeriesZ stat = window(
                    series.service(),
                    converted.getKey(),
                    DetectorWindows.attributes(series.id()),
                    values,
                    onsetMillis,
                    lookbackMillis,
                    locate);
            if (stat != null) {
                found.add(
                        SampleConversion.isHistogramCount(converted.getKey(), samples)
                                ? stat.asHistogramCount()
                                : stat);
            }
        }
        stats.addAll(found);
        return true;
    }

    /**
     * The windowing rules, shared with the series derived from spans. {@code values} are in time order; null when
     * there is nothing recent or too little before it.
     */
    static SeriesZ window(
            String service,
            String metric,
            String attributes,
            List<Value> values,
            long onsetMillis,
            long lookbackMillis,
            boolean locate) {
        int newest = values.size();
        int split = newest;
        while (split > 0 && values.get(split - 1).millis() >= onsetMillis) {
            split--;
        }
        if (split == newest) {
            return null;
        }
        // slowly exported series: one sample must not decide, and a sparse baseline reaches further back
        split = Math.max(0, Math.min(split, newest - MIN_WINDOW_SAMPLES));
        int start = 0;
        while (split - start > MIN_BASELINE_SAMPLES && values.get(start).millis() < onsetMillis - lookbackMillis) {
            start++;
        }
        if (split - start < MIN_BASELINE_SAMPLES
                || values.get(split - 1).millis() - values.get(start).millis() < MIN_BASELINE_MILLIS) {
            return null;
        }
        RobustStats.Baseline baseline = RobustStats.baseline(numbers(values.subList(start, split)));
        double[] recent = numbers(values.subList(split, newest));
        double recentMedian = RobustStats.median(recent);
        long movedAt = onsetMillis;
        if (locate) {
            int change = Math.min(split + RobustStats.changePoint(recent), newest - MIN_WINDOW_SAMPLES);
            double since = RobustStats.median(numbers(values.subList(change, newest)));
            // a series already back to normal is judged by the whole window
            if (Math.abs(baseline.z(since)) >= Math.abs(baseline.z(recentMedian))) {
                recentMedian = since;
                movedAt = values.get(change).millis();
            }
        }
        return new SeriesZ(service, metric, attributes, recentMedian, baseline, movedAt);
    }

    private static double[] numbers(List<Value> values) {
        return values.stream().mapToDouble(Value::value).toArray();
    }
}
