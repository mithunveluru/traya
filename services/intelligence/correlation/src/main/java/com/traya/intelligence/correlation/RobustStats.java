package com.traya.intelligence.correlation;

import java.util.Arrays;

/** Median / MAD / robust z-score — outlier-resistant, no distribution assumptions (ADR-5). */
public final class RobustStats {

    // scales MAD to the stddev of a normal distribution
    private static final double MAD_SCALE = 1.4826;
    // 5th to 95th percentile of a normal distribution, in standard deviations
    private static final double NORMAL_SPREAD = 3.29;
    private static final double MIN_RELATIVE_SCALE = 0.05;
    // a constant baseline makes any move infinitely unlikely, which says nothing about its size
    private static final double MAX_Z = 100;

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

    /** What is normal for a series: its median and how far it usually strays from it. */
    public record Baseline(double median, double scale) {

        public double z(double value) {
            return Math.clamp((value - median) / scale, -MAX_Z, MAX_Z);
        }
    }

    /**
     * The scale is the widest of the MAD, the 5th to 95th percentile spread, which sees the bursts and drift the MAD
     * ignores, and a share of the median, below which a move is too small to matter however steady the series was.
     */
    public static Baseline baseline(double[] values) {
        double median = median(values);
        double scale = Math.max(
                Math.max(MAD_SCALE * mad(values), spread(values) / NORMAL_SPREAD),
                Math.max(Math.abs(median) * MIN_RELATIVE_SCALE, Double.MIN_NORMAL));
        return new Baseline(median, scale);
    }

    /** Index of the first value after the likeliest single shift in level (CUSUM); 0 if the values never leave it. */
    public static int changePoint(double[] values) {
        double mean = Arrays.stream(values).average().orElse(0);
        double sum = 0;
        double furthest = 0;
        int change = 0;
        for (int i = 0; i < values.length - 1; i++) {
            sum += values[i] - mean;
            if (Math.abs(sum) > furthest) {
                furthest = Math.abs(sum);
                change = i + 1;
            }
        }
        return change;
    }

    public static double robustZ(double value, double[] baseline) {
        return baseline(baseline).z(value);
    }

    private static double spread(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int last = sorted.length - 1;
        return sorted[Math.min((int) (sorted.length * 0.95), last)] - sorted[(int) (sorted.length * 0.05)];
    }
}
