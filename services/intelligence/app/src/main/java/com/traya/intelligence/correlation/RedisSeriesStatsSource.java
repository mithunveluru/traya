package com.traya.intelligence.correlation;

import java.util.ArrayList;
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

    private final StringRedisTemplate redis;

    RedisSeriesStatsSource(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public List<SeriesZ> seriesStats(String tenantId, Set<String> services, long onsetMillis, long lookbackMillis) {
        List<SeriesZ> stats = new ArrayList<>();
        for (String service : services) {
            String prefix = "win:" + tenantId + ":" + service + ":";
            for (String key : scan(prefix + "*")) {
                String metricName = key.substring(prefix.length());
                SeriesZ z = seriesZ(service, metricName, key, onsetMillis, lookbackMillis);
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

    private SeriesZ seriesZ(String service, String metricName, String key, long onsetMillis, long lookbackMillis) {
        List<String> entries = redis.opsForList().range(key, 0, -1);
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<Double> baseline = new ArrayList<>();
        List<Double> window = new ArrayList<>();
        long firstAnomalousMillis = onsetMillis;
        for (String entry : entries) {
            int sep = entry.indexOf(':');
            if (sep <= 0) {
                continue;
            }
            long tsMillis = Long.parseLong(entry.substring(0, sep)) / 1_000_000;
            double value = Double.parseDouble(entry.substring(sep + 1));
            if (tsMillis < onsetMillis - lookbackMillis) {
                continue;
            }
            if (tsMillis < onsetMillis) {
                baseline.add(value);
            } else {
                window.add(value);
            }
        }
        if (baseline.size() < MIN_BASELINE_SAMPLES || window.isEmpty()) {
            return null;
        }
        double[] baselineArray =
                baseline.stream().mapToDouble(Double::doubleValue).toArray();
        double windowMedian = RobustStats.median(
                window.stream().mapToDouble(Double::doubleValue).toArray());
        double z = RobustStats.robustZ(windowMedian, baselineArray);
        return new SeriesZ(service, metricName, z, firstAnomalousMillis, windowMedian);
    }
}
