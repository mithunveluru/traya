package com.traya.intelligence.correlation;

import com.traya.intelligence.correlation.SampleConversion.Value;
import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

/**
 * Turns bucketed span counts into the series the detector judges: rate, error ratio, rate-limited ratio and p95
 * latency of the requests a service received, and the same but rate limiting for each dependency it called.
 */
final class SpanSeries {

    static final long BUCKET_MILLIS = 15_000;

    // sdks export every 5 s by default, and collectors batch again
    private static final long ARRIVAL_MILLIS = 15_000;
    // below this one failure moves the ratio by more than 20 points and a p95 is just the slowest request
    private static final int MIN_BUCKET_REQUESTS = 5;
    private static final double MIN_RATIO_SCALE = 0.01;
    // timers, scheduling and garbage collection alone move a latency this much
    private static final double MIN_LATENCY_SCALE_MILLIS = 1;

    private record Series(String service, String dependency) {}

    private SpanSeries() {}

    static List<SeriesZ> stats(List<SpanBucket> buckets, long onsetMillis, long lookbackMillis, long nowMillis) {
        // the newest bucket may still fill up, and past it silence means late data, not idle services
        long newest = buckets.stream()
                .mapToLong(SpanBucket::endMillis)
                .filter(end -> end - BUCKET_MILLIS <= nowMillis)
                .max()
                .orElse(0);
        long last = Math.min(
                newest - BUCKET_MILLIS, Math.floorDiv(nowMillis - ARRIVAL_MILLIS, BUCKET_MILLIS) * BUCKET_MILLIS);
        List<SeriesZ> stats = new ArrayList<>();
        buckets.stream()
                .filter(b -> b.endMillis() <= last)
                .sorted(Comparator.comparingLong(SpanBucket::endMillis))
                .collect(Collectors.groupingBy(b -> new Series(b.service(), b.dependency())))
                .forEach((series, own) -> addStats(stats, series, own, last, onsetMillis, lookbackMillis));
        return stats;
    }

    private static void addStats(
            List<SeriesZ> stats, Series series, List<SpanBucket> buckets, long last, long onset, long lookback) {
        boolean entry = series.dependency().isEmpty();
        String prefix = entry ? "request." : "dependency." + series.dependency() + ".";

        SeriesZ perBucket = RedisSeriesStatsSource.window(
                series.service(), "requests", "", requestsWithGaps(buckets, last), onset, lookback, false);
        if (perBucket != null) {
            // counts scatter by their square root even when nothing changes
            double chance = Math.sqrt(Math.max(perBucket.baseline().median(), 1));
            double seconds = BUCKET_MILLIS / 1000.0;
            stats.add(new SeriesZ(
                    series.service(),
                    prefix + "rate",
                    perBucket.recentMedian() / seconds,
                    new RobustStats.Baseline(
                            perBucket.baseline().median() / seconds,
                            Math.max(perBucket.baseline().scale(), chance) / seconds),
                    perBucket.firstAnomalousMillis()));
        }

        List<SpanBucket> judged = buckets.stream()
                .filter(b -> b.requests() >= MIN_BUCKET_REQUESTS)
                .toList();
        SeriesZ judgedRequests = window(series, "requests", judged, SpanBucket::requests, onset, lookback);
        if (judgedRequests == null) {
            return;
        }
        // one failure in a typical bucket is one unit, so it takes several to stand out
        double ratioScale = Math.max(MIN_RATIO_SCALE, 1 / judgedRequests.recentMedian());
        add(
                stats,
                window(series, prefix + "error_ratio", judged, ratio(SpanBucket::errors), onset, lookback),
                ratioScale);
        if (entry) {
            add(
                    stats,
                    window(
                            series,
                            prefix + "rate_limited_ratio",
                            judged,
                            ratio(SpanBucket::rateLimited),
                            onset,
                            lookback),
                    ratioScale);
        }
        add(
                stats,
                window(series, prefix + "duration.p95", judged, SpanBucket::p95Millis, onset, lookback),
                MIN_LATENCY_SCALE_MILLIS);
    }

    private static ToDoubleFunction<SpanBucket> ratio(ToDoubleFunction<SpanBucket> part) {
        return b -> part.applyAsDouble(b) / b.requests();
    }

    private static SeriesZ window(
            Series series,
            String metric,
            List<SpanBucket> buckets,
            ToDoubleFunction<SpanBucket> value,
            long onset,
            long lookback) {
        List<Value> samples = buckets.stream()
                .map(b -> new Value(b.endMillis(), value.applyAsDouble(b)))
                .toList();
        return RedisSeriesStatsSource.window(series.service(), metric, "", samples, onset, lookback, false);
    }

    private static void add(Collection<SeriesZ> stats, SeriesZ stat, double minScale) {
        RobustStats.Baseline baseline = stat.baseline();
        stats.add(new SeriesZ(
                stat.service(),
                stat.metricName(),
                stat.recentMedian(),
                new RobustStats.Baseline(baseline.median(), Math.max(baseline.scale(), minScale)),
                stat.firstAnomalousMillis()));
    }

    /** A bucket nothing ended in leaves no row, but for a rate it is a zero. */
    private static List<Value> requestsWithGaps(List<SpanBucket> buckets, long last) {
        List<Value> samples = new ArrayList<>();
        long next = buckets.get(0).endMillis();
        for (SpanBucket bucket : buckets) {
            for (; next < bucket.endMillis(); next += BUCKET_MILLIS) {
                samples.add(new Value(next, 0));
            }
            samples.add(new Value(next, bucket.requests()));
            next += BUCKET_MILLIS;
        }
        for (; next <= last; next += BUCKET_MILLIS) {
            samples.add(new Value(next, 0));
        }
        return samples;
    }
}
