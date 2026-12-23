package com.traya.intelligence.correlation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Computes robust z-scores from the detector windows the stream-processor
 * maintains (win:{tenant}:{service}:{metric} lists of "tsNanos:value").
 * Baseline = samples before onset; window = samples from onset to now.
 */
@Component
class RedisSeriesStatsSource implements SeriesStatsSource {

    private static final int MIN_BASELINE_SAMPLES = 10;
    private static final int MIN_WINDOW_SAMPLES = 3;
    // ten samples of a series reported every second are ten seconds, too short to know what is normal
    private static final long MIN_BASELINE_MILLIS = 5 * 60_000;

    record Sample(long millis, double value) {}

    private final StringRedisTemplate redis;

    RedisSeriesStatsSource(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public List<SeriesZ> seriesStats(String tenantId, Set<String> services, long onsetMillis, long lookbackMillis) {
        return read(tenantId, services, onsetMillis, lookbackMillis, false);
    }

    @Override
    public List<SeriesZ> changes(String tenantId, Set<String> services, long fromMillis, long lookbackMillis) {
        return read(tenantId, services, fromMillis, lookbackMillis, true);
    }

    private List<SeriesZ> read(
            String tenantId, Set<String> services, long onsetMillis, long lookbackMillis, boolean locate) {
        List<SeriesZ> stats = new ArrayList<>();
        for (String service : services) {
            String prefix = "win:" + tenantId + ":" + service + ":";
            for (String key : scan(prefix + "*")) {
                String metricName = key.substring(prefix.length());
                SeriesZ z = seriesZ(service, metricName, key, onsetMillis, lookbackMillis, locate);
                if (z != null) {
                    stats.add(z);
                }
            }
        }
        return stats;
    }

    private List<String> scan(String pattern) {
        List<String> keys = new ArrayList<>();
        try (Cursor<String> cursor =
                redis.scan(ScanOptions.scanOptions().match(pattern).count(500).build())) {
            cursor.forEachRemaining(keys::add);
        }
        return keys;
    }

    private SeriesZ seriesZ(
            String service, String metricName, String key, long onsetMillis, long lookbackMillis, boolean locate) {
        List<String> entries = redis.opsForList().range(key, 0, -1);
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<Sample> samples =
                entries.stream().map(RedisSeriesStatsSource::parse).toList();
        return window(service, metricName, samples, onsetMillis, lookbackMillis, locate);
    }

    /** The windowing rules, shared with the series derived from spans. */
    static SeriesZ window(String service, String metricName, List<Sample> all, long onsetMillis, long lookbackMillis) {
        return window(service, metricName, all, onsetMillis, lookbackMillis, false);
    }

    private static SeriesZ window(
            String service,
            String metricName,
            List<Sample> all,
            long onsetMillis,
            long lookbackMillis,
            boolean locate) {
        List<Sample> samples = all.stream()
                .filter(sample -> sample != null && sample.millis() >= onsetMillis - 2 * lookbackMillis)
                .sorted(Comparator.comparingLong(Sample::millis))
                .toList();
        int newest = samples.size();
        int split = newest;
        while (split > 0 && samples.get(split - 1).millis() >= onsetMillis) {
            split--;
        }
        if (split == newest) {
            return null;
        }
        // slowly exported series: one sample must not decide, and a sparse baseline reaches further back
        split = Math.max(0, Math.min(split, newest - MIN_WINDOW_SAMPLES));
        int start = 0;
        while (split - start > MIN_BASELINE_SAMPLES && samples.get(start).millis() < onsetMillis - lookbackMillis) {
            start++;
        }
        if (split - start < MIN_BASELINE_SAMPLES
                || samples.get(split - 1).millis() - samples.get(start).millis() < MIN_BASELINE_MILLIS) {
            return null;
        }
        RobustStats.Baseline baseline = RobustStats.baseline(values(samples.subList(start, split)));
        double windowMedian = RobustStats.median(values(samples.subList(split, newest)));
        if (locate) {
            int change = Math.min(
                    split + RobustStats.changePoint(values(samples.subList(split, newest))),
                    newest - MIN_WINDOW_SAMPLES);
            double since = RobustStats.median(values(samples.subList(change, newest)));
            // a series already back to normal is judged by the whole window
            if (Math.abs(baseline.z(since)) >= Math.abs(baseline.z(windowMedian))) {
                return new SeriesZ(
                        service,
                        metricName,
                        since,
                        baseline,
                        samples.get(change).millis());
            }
        }
        return new SeriesZ(service, metricName, windowMedian, baseline, onsetMillis);
    }

    private static Sample parse(String entry) {
        int sep = entry.indexOf(':');
        if (sep <= 0) {
            return null;
        }
        return new Sample(
                Long.parseLong(entry.substring(0, sep)) / 1_000_000, Double.parseDouble(entry.substring(sep + 1)));
    }

    private static double[] values(List<Sample> samples) {
        return samples.stream().mapToDouble(Sample::value).toArray();
    }
}
