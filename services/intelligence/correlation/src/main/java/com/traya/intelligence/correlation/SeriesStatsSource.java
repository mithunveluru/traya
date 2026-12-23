package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;

/**
 * Robust z-scores of every known metric series for a set of services,
 * comparing the blast window against the pre-onset baseline (Redis adapter).
 */
public interface SeriesStatsSource {

    /** {@code attributes} tells apart the series of one metric, empty when there is only one. */
    record SeriesZ(
            String service,
            String metricName,
            String attributes,
            double recentMedian,
            RobustStats.Baseline baseline,
            long firstAnomalousMillis) {

        public SeriesZ(
                String service,
                String metricName,
                double recentMedian,
                RobustStats.Baseline baseline,
                long firstAnomalousMillis) {
            this(service, metricName, "", recentMedian, baseline, firstAnomalousMillis);
        }

        public double z() {
            return baseline.z(recentMedian);
        }
    }

    List<SeriesZ> seriesStats(String tenantId, Set<String> services, long onsetMillis, long lookbackMillis);
}
