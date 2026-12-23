package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.traya.intelligence.correlation.SampleConversion.Value;
import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.MetricMeaning.Histogram;
import com.traya.telemetry.MetricMeaning.Temporality;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import com.traya.telemetry.WindowSample;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SampleConversionTest {

    private static final long T0 = 1_700_000_000L;
    private static final List<Double> BOUNDS = List.of(0.1, 0.5, 2.0);

    /** Stored and read back, so the text form is covered too. Times are in seconds after T0. */
    private static WindowSample point(long second, double value, MetricMeaning meaning) {
        Signal s = Signal.builder()
                .tenantId("t")
                .serviceName("s")
                .type(SignalType.METRIC)
                .name("m.count")
                .timestampUnixNano((T0 + second) * 1_000_000_000)
                .value(value)
                .metricMeaning(meaning)
                .build();
        return WindowSample.decode(s.timestampUnixNano(), WindowSample.encode(s));
    }

    private static WindowSample counter(Temporality temporality, long second, Long start, double value) {
        return point(second, value, new MetricMeaning(temporality, true, nanos(start), null));
    }

    private static WindowSample histogram(
            Temporality temporality, long second, Long start, Double sum, List<Double> bounds, Long... counts) {
        long count = Arrays.stream(counts).mapToLong(Long::longValue).sum();
        var histogram = new Histogram(sum, bounds, List.of(counts));
        return point(second, count, new MetricMeaning(temporality, true, nanos(start), histogram));
    }

    private static Long nanos(Long second) {
        return second == null ? null : (T0 + second) * 1_000_000_000;
    }

    private static List<Double> values(String metric, WindowSample... samples) {
        return SampleConversion.convert("m.count", List.of(samples)).getOrDefault(metric, List.of()).stream()
                .map(Value::value)
                .toList();
    }

    @Test
    void aSumThatCanFallIsALevel() {
        var queue = new MetricMeaning(Temporality.CUMULATIVE, false, nanos(0L), null);

        assertThat(values("m.count", point(10, 7, queue), point(20, 4, queue))).containsExactly(7.0, 4.0);
    }

    @Test
    void aCumulativeCounterIsARatePerSecondWhateverTheInterval() {
        assertThat(values(
                        "m.count",
                        counter(Temporality.CUMULATIVE, 10, 0L, 1000),
                        counter(Temporality.CUMULATIVE, 20, 0L, 1050),
                        counter(Temporality.CUMULATIVE, 60, 0L, 1250)))
                .containsExactly(5.0, 5.0);
    }

    @Test
    void aDeltaCounterIsARateOverTheIntervalItNames() {
        // idle from 10 to 50, which a sender may simply not report
        assertThat(values("m.count", counter(Temporality.DELTA, 10, 0L, 50), counter(Temporality.DELTA, 60, 50L, 50)))
                .containsExactly(5.0, 5.0);
    }

    @Test
    void aDeltaCounterWithoutAStartIsMeasuredFromThePointBefore() {
        assertThat(values(
                        "m.count", counter(Temporality.DELTA, 10, null, 50), counter(Temporality.DELTA, 20, null, 50)))
                .containsExactly(5.0);
    }

    @Test
    void theIntervalOfARestartHasNoRate() {
        List<Double> named = values(
                "m.count",
                counter(Temporality.CUMULATIVE, 10, 0L, 100),
                counter(Temporality.CUMULATIVE, 20, 0L, 150),
                // already past the old value, only the start gives the restart away
                counter(Temporality.CUMULATIVE, 30, 21L, 900),
                counter(Temporality.CUMULATIVE, 40, 21L, 950));
        List<Double> unnamed = values(
                "m.count",
                counter(Temporality.CUMULATIVE, 10, null, 100),
                counter(Temporality.CUMULATIVE, 20, null, 150),
                counter(Temporality.CUMULATIVE, 30, null, 20),
                counter(Temporality.CUMULATIVE, 40, null, 70));

        assertThat(named).containsExactly(5.0, 5.0);
        assertThat(unnamed).containsExactly(5.0, 5.0);
    }

    @Test
    void replicasAreNotSubtractedFromEachOther() {
        assertThat(values(
                        "m.count",
                        counter(Temporality.CUMULATIVE, 10, 0L, 9000),
                        counter(Temporality.CUMULATIVE, 11, 5L, 30),
                        counter(Temporality.CUMULATIVE, 20, 0L, 9050),
                        counter(Temporality.CUMULATIVE, 21, 5L, 80)))
                .containsExactly(5.0, 5.0);
    }

    @Test
    void cumulativeAndDeltaHistogramsGiveTheSamePercentile() {
        List<Double> delta = values("m.p95", histogram(Temporality.DELTA, 20, 10L, 40.0, BOUNDS, 80L, 10L, 10L, 0L));
        List<Double> cumulative = values(
                "m.p95",
                histogram(Temporality.CUMULATIVE, 10, 0L, 60.0, BOUNDS, 900L, 5L, 0L, 0L),
                histogram(Temporality.CUMULATIVE, 20, 0L, 100.0, BOUNDS, 980L, 15L, 10L, 0L));

        // rank 95 is halfway through the bucket from 0.5 to 2
        assertThat(delta).singleElement().satisfies(v -> assertThat(v).isCloseTo(1.25, within(1e-9)));
        assertThat(cumulative).isEqualTo(delta);
    }

    @Test
    void thePercentileInTheUnboundedBucketIsTheLastBound() {
        assertThat(values("m.p95", histogram(Temporality.DELTA, 10, 0L, null, BOUNDS, 0L, 0L, 0L, 9L)))
                .containsExactly(2.0);
    }

    @Test
    void aHistogramWithoutBucketsFallsBackToTheMean() {
        var plain = histogram(Temporality.DELTA, 10, 0L, 40.0, List.of(), 10L);
        var bare = point(
                20,
                10,
                new MetricMeaning(Temporality.DELTA, true, nanos(10L), new Histogram(60.0, List.of(), List.of())));

        assertThat(values("m.mean", plain, bare)).containsExactly(4.0, 6.0);
        assertThat(values("m.p95", plain, bare)).isEmpty();
    }

    @Test
    void anIntervalWithoutObservationsHasARateButNoLatency() {
        var idle = histogram(Temporality.DELTA, 10, 0L, 0.0, BOUNDS, 0L, 0L, 0L, 0L);

        assertThat(SampleConversion.convert("m.count", List.of(idle)))
                .isEqualTo(Map.of("m.count", List.of(new Value((T0 + 10) * 1000, 0))));
    }

    @Test
    void bucketsThatWereMergedSinceAreStillComparable() {
        assertThat(values(
                        "m.p95",
                        histogram(Temporality.CUMULATIVE, 10, 0L, 1.0, List.of(1.0, 2.0, 4.0), 0L, 5L, 5L, 0L),
                        histogram(Temporality.CUMULATIVE, 20, 0L, 1.0, List.of(1.0, 4.0, 16.0), 0L, 10L, 100L, 0L)))
                .singleElement()
                .satisfies(v -> assertThat(v).isCloseTo(4 + 12 * 0.95, within(1e-9)));
    }
}
