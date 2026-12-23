package com.traya.telemetry;

import com.traya.telemetry.MetricMeaning.Histogram;
import com.traya.telemetry.MetricMeaning.Temporality;
import java.util.List;

/**
 * One raw point of a detector window. Text form: {@code value} for a level, {@code value:c|d:startMillis} for a
 * counter, {@code count:c|d:startMillis:sum:bound=count,...} for a histogram; unknown parts are empty.
 *
 * @param temporality null for a level
 * @param startMillis when counting began, 0 when unknown
 * @param histogram null unless the point is one
 */
public record WindowSample(
        long millis, double value, Temporality temporality, long startMillis, WindowSample.Buckets histogram) {

    /**
     * Upper bounds in ascending order, the last possibly infinite, with their counts. Runs of empty buckets are left
     * out, except the one before a filled bucket, which gives that bucket its lower bound.
     */
    public record Buckets(double sum, double[] bounds, long[] counts) {}

    public static String encode(Signal s) {
        MetricMeaning m = s.metricMeaning();
        // a sum that can fall is a level
        if (m == null || !m.monotonic()) {
            return Double.toString(s.value());
        }
        String counter = s.value()
                + (m.temporality() == Temporality.CUMULATIVE ? ":c:" : ":d:")
                + (m.startUnixNano() == null ? "" : m.startUnixNano() / 1_000_000);
        if (m.histogram() == null) {
            return counter;
        }
        return counter + ":" + (m.histogram().sum() == null ? "" : m.histogram().sum()) + ":" + buckets(m.histogram());
    }

    private static String buckets(Histogram h) {
        StringBuilder out = new StringBuilder();
        List<Double> bounds = h.bounds();
        for (int i = 0; i < h.counts().size(); i++) {
            long count = h.counts().get(i);
            if (count == 0) {
                continue;
            }
            if (i > 0 && h.counts().get(i - 1) == 0) {
                out.append(bounds.get(i - 1)).append("=0,");
            }
            out.append(i < bounds.size() ? bounds.get(i) : Double.POSITIVE_INFINITY)
                    .append('=')
                    .append(count)
                    .append(',');
        }
        return out.toString();
    }

    public static WindowSample decode(long tsNanos, String text) {
        long millis = tsNanos / 1_000_000;
        int sep = text.indexOf(':');
        if (sep < 0) {
            return new WindowSample(millis, Double.parseDouble(text), null, 0, null);
        }
        String[] parts = text.split(":", -1);
        return new WindowSample(
                millis,
                Double.parseDouble(parts[0]),
                parts[1].equals("c") ? Temporality.CUMULATIVE : Temporality.DELTA,
                parts[2].isEmpty() ? 0 : Long.parseLong(parts[2]),
                parts.length == 3 ? null : parseBuckets(parts[3], parts[4]));
    }

    private static Buckets parseBuckets(String sum, String text) {
        String[] pairs = text.isEmpty() ? new String[0] : text.split(",");
        double[] bounds = new double[pairs.length];
        long[] counts = new long[pairs.length];
        for (int i = 0; i < pairs.length; i++) {
            int eq = pairs[i].indexOf('=');
            bounds[i] = Double.parseDouble(pairs[i].substring(0, eq));
            counts[i] = Long.parseLong(pairs[i].substring(eq + 1));
        }
        return new Buckets(sum.isEmpty() ? Double.NaN : Double.parseDouble(sum), bounds, counts);
    }
}
