package com.traya.intelligence.correlation;

import java.util.Arrays;

/** Median / MAD / robust z-score — outlier-resistant, no distribution assumptions (ADR-5). */
public final class RobustStats {

    // scales MAD to the stddev of a normal distribution
    private static final double MAD_SCALE = 1.4826;

    private RobustStats() {}

    public static double median(double[] values) {
        if (values.length == 0) {
            throw new IllegalArgumentException("median of empty array");
        }
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
    }

    public static double mad(double[] values) {
        double median = median(values);
        double[] deviations = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            deviations[i] = Math.abs(values[i] - median);
        }
        return median(deviations);
    }

    /** Robust z of {@code value} against a baseline; zero-MAD (constant series) guards to a tiny scale. */
    public static double robustZ(double value, double[] baseline) {
        double median = median(baseline);
        double scale = MAD_SCALE * mad(baseline);
        if (scale == 0) {
            scale = Math.max(Math.abs(median) * 0.01, 1e-9);
        }
        return (value - median) / scale;
    }
}
