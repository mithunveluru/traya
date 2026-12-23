package com.traya.telemetry;

import java.util.List;

/**
 * How the value of a sum or histogram point is to be read. Gauges have none: their value is the level itself.
 * Both signals made from one histogram point carry {@code histogram}; only the {@code .count} one has its buckets.
 *
 * @param startUnixNano when counting began, null when the sender did not say
 */
public record MetricMeaning(Temporality temporality, boolean monotonic, Long startUnixNano, Histogram histogram) {

    public enum Temporality {
        DELTA,
        CUMULATIVE
    }

    /** {@code counts} has one entry more than {@code bounds}, the last one unbounded; both may be empty. */
    public record Histogram(Double sum, List<Double> bounds, List<Long> counts) {
        public Histogram {
            bounds = List.copyOf(bounds);
            counts = List.copyOf(counts);
        }
    }
}
