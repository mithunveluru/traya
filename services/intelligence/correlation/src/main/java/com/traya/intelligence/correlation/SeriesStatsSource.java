package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;

/**
 * Robust z-scores of every known metric series for a set of services,
 * comparing the blast window against the pre-onset baseline (Redis adapter).
 */
public interface SeriesStatsSource {

    record SeriesZ(
            String service,
            String metricName,
            double recentMedian,
            RobustStats.Baseline baseline,
            long firstAnomalousMillis) {

        public double z() {
            return baseline.z(recentMedian);
        }
    }

    List<SeriesZ> seriesStats(String tenantId, Set<String> services, long onsetMillis, long lookbackMillis);

    /**
     * The same from {@code fromMillis} on, but each series is timed at its own change and judged by its values since
     * then, so healthy samples before the change do not hide it.
     */
    default List<SeriesZ> changes(String tenantId, Set<String> services, long fromMillis, long lookbackMillis) {
        return seriesStats(tenantId, services, fromMillis, lookbackMillis);
    }
}
