package com.traya.intelligence.correlation;

import com.traya.telemetry.MetricMeaning.Temporality;
import com.traya.telemetry.WindowSample;
import com.traya.telemetry.WindowSample.Buckets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns raw window samples into values that can be compared over time: levels as they are, counters as a rate per
 * second, histograms as a request rate and the latency of each interval.
 */
final class SampleConversion {

    record Value(long millis, double value) {}

    private static final double PERCENTILE = 0.95;

    private SampleConversion() {}

    /** Samples in time order to values by metric name; only a histogram has more than one name. */
    static Map<String, List<Value>> convert(String metric, List<WindowSample> samples) {
        Map<String, List<Value>> converted = new LinkedHashMap<>();
        // a cumulative count is only comparable with one that began at the same moment: replicas that share an
        // attribute set, and a process before and after its restart, each count on their own
        Map<Long, WindowSample> lastByStart = new HashMap<>();
        WindowSample previous = null;
        for (WindowSample s : samples) {
            if (s.temporality() == null) {
                add(converted, metric, s.millis(), s.value());
                continue;
            }
            WindowSample interval;
            long since;
            if (s.temporality() == Temporality.CUMULATIVE) {
                WindowSample last = lastByStart.put(s.startMillis(), s);
                interval = last == null ? null : difference(last, s);
                since = last == null ? 0 : last.millis();
            } else {
                interval = s;
                since = s.startMillis() > 0 ? s.startMillis() : previous == null ? 0 : previous.millis();
                previous = s;
            }
            // nothing to compare with, or a reset: what was counted in this interval is unknown
            if (interval == null || since == 0 || s.millis() <= since) {
                continue;
            }
            add(converted, metric, s.millis(), interval.value() * 1000 / (s.millis() - since));
            if (interval.histogram() != null && interval.value() > 0) {
                addLatency(converted, metric, interval);
            }
        }
        return converted;
    }

    /** Whether {@code metric} among the converted names is how often the histogram in {@code samples} was recorded. */
    static boolean isHistogramCount(String metric, List<WindowSample> samples) {
        return metric.endsWith(".count") && samples.stream().anyMatch(s -> s.histogram() != null);
    }

    private static void add(Map<String, List<Value>> converted, String metric, long millis, double value) {
        converted.computeIfAbsent(metric, m -> new ArrayList<>()).add(new Value(millis, value));
    }

    private static void addLatency(Map<String, List<Value>> converted, String metric, WindowSample interval) {
        String name = metric.substring(0, metric.length() - ".count".length());
        Buckets h = interval.histogram();
        double p95 = percentile(h);
        double mean = h.sum() / interval.value();
        if (!Double.isNaN(p95)) {
            add(converted, name + ".p95", interval.millis(), p95);
        } else if (!Double.isNaN(mean)) {
            add(converted, name + ".mean", interval.millis(), mean);
        }
    }

    /** What happened between two cumulative points, null after a reset. */
    private static WindowSample difference(WindowSample from, WindowSample to) {
        if (to.value() < from.value()) {
            return null;
        }
        Buckets buckets = null;
        if (to.histogram() != null) {
            buckets = from.histogram() == null ? null : difference(from.histogram(), to.histogram());
            if (buckets == null) {
                return null;
            }
        }
        return new WindowSample(to.millis(), to.value() - from.value(), to.temporality(), to.startMillis(), buckets);
    }

    private static Buckets difference(Buckets from, Buckets to) {
        long[] counts = to.counts().clone();
        for (int i = 0; i < from.counts().length; i++) {
            if (from.counts()[i] == 0) {
                continue;
            }
            // an exponential histogram may have merged its buckets since, which keeps every second bound
            int found = Arrays.binarySearch(to.bounds(), from.bounds()[i]);
            int bucket = found >= 0 ? found : -found - 1;
            if (bucket == counts.length || counts[bucket] < from.counts()[i]) {
                return null;
            }
            counts[bucket] -= from.counts()[i];
        }
        return new Buckets(to.sum() - from.sum(), to.bounds(), counts);
    }

    /** Interpolated within its bucket, NaN if the buckets have no finite bound. */
    private static double percentile(Buckets h) {
        double rank = PERCENTILE * Arrays.stream(h.counts()).sum();
        double below = 0;
        for (int i = 0; i < h.counts().length; i++) {
            if (h.counts()[i] > 0 && below + h.counts()[i] >= rank) {
                double upper = h.bounds()[i];
                double lower = i > 0 ? h.bounds()[i - 1] : Double.isInfinite(upper) ? Double.NaN : Math.min(0, upper);
                return Double.isInfinite(upper) ? lower : lower + (upper - lower) * (rank - below) / h.counts()[i];
            }
            below += h.counts()[i];
        }
        return Double.NaN;
    }
}
