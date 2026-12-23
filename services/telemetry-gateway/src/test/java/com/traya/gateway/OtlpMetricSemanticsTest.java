package com.traya.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.Signal;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What an OTLP metric means has to survive normalization, wherever it is later interpreted. */
class OtlpMetricSemanticsTest {

    private static final long TS = 1_737_045_600_000_000_000L;

    private static OtlpSignalMapper.Mapped map(Metric.Builder metric) {
        return OtlpSignalMapper.fromMetrics(
                ExportMetricsServiceRequest.newBuilder()
                        .addResourceMetrics(ResourceMetrics.newBuilder()
                                .addScopeMetrics(ScopeMetrics.newBuilder().addMetrics(metric.setName("m"))))
                        .build(),
                "acme");
    }

    private static NumberDataPoint point() {
        return NumberDataPoint.newBuilder()
                .setStartTimeUnixNano(TS - 60_000_000_000L)
                .setTimeUnixNano(TS)
                .setAsDouble(1200)
                .build();
    }

    private static List<Signal> sum(AggregationTemporality temporality, boolean monotonic) {
        return map(Metric.newBuilder()
                        .setSum(Sum.newBuilder()
                                .setAggregationTemporality(temporality)
                                .setIsMonotonic(monotonic)
                                .addDataPoints(point())))
                .signals();
    }

    private static List<Signal> histogram(List<Long> bucketCounts) {
        return map(Metric.newBuilder()
                        .setHistogram(Histogram.newBuilder()
                                .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                                .addDataPoints(HistogramDataPoint.newBuilder()
                                        .setTimeUnixNano(TS)
                                        .setCount(100)
                                        .setSum(10_000)
                                        .addAllExplicitBounds(List.of(50.0, 150.0, 1000.0))
                                        .addAllBucketCounts(bucketCounts))))
                .signals();
    }

    @Test
    void aCumulativeCounterIsNotMistakenForAGauge() {
        List<Signal> gauge = map(Metric.newBuilder().setGauge(Gauge.newBuilder().addDataPoints(point())))
                .signals();

        assertThat(sum(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE, true))
                .isNotEqualTo(gauge);
    }

    @Test
    void aCumulativeCounterIsNotMistakenForADeltaCounter() {
        assertThat(sum(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE, true))
                .isNotEqualTo(sum(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA, true));
    }

    @Test
    void aSlowTailIsVisibleWhenCountAndSumAreUnchanged() {
        List<Signal> allAround100ms = histogram(List.of(0L, 100L, 0L, 0L));
        List<Signal> fastWithASlowTail = histogram(List.of(92L, 0L, 0L, 8L));

        assertThat(fastWithASlowTail).isNotEqualTo(allAround100ms);
    }

    @Test
    void anExponentialHistogramIsIngested() {
        var mapped = map(Metric.newBuilder()
                .setExponentialHistogram(ExponentialHistogram.newBuilder()
                        .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_DELTA)
                        .addDataPoints(ExponentialHistogramDataPoint.newBuilder()
                                .setTimeUnixNano(TS)
                                .setCount(100)
                                .setSum(10_000)
                                .setPositive(ExponentialHistogramDataPoint.Buckets.newBuilder()
                                        .setOffset(6)
                                        .addBucketCounts(100)))));

        assertThat(mapped.dropped()).as("dropped data points").isZero();
        assertThat(mapped.signals()).isNotEmpty();
    }

    @Test
    void aHistogramKeepsItsTwoNamesAndCarriesItsBucketsOnce() {
        List<Signal> signals = histogram(List.of(92L, 0L, 0L, 8L));

        assertThat(signals).extracting(Signal::name).containsExactly("m.count", "m.sum");
        assertThat(signals).extracting(Signal::value).containsExactly(100.0, 10_000.0);
        assertThat(signals.get(0).metricMeaning().histogram())
                .isEqualTo(
                        new MetricMeaning.Histogram(10_000.0, List.of(50.0, 150.0, 1000.0), List.of(92L, 0L, 0L, 8L)));
        assertThat(signals.get(1).metricMeaning().histogram())
                .isEqualTo(new MetricMeaning.Histogram(10_000.0, List.of(), List.of()));
    }

    @Test
    void exponentialBucketsGetTheirBoundsWrittenOut() {
        var mapped = map(Metric.newBuilder()
                .setExponentialHistogram(ExponentialHistogram.newBuilder()
                        .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                        .addDataPoints(ExponentialHistogramDataPoint.newBuilder()
                                .setStartTimeUnixNano(TS - 1)
                                .setTimeUnixNano(TS)
                                .setCount(10)
                                .setScale(1)
                                .setZeroCount(1)
                                .setNegative(ExponentialHistogramDataPoint.Buckets.newBuilder()
                                        .setOffset(2)
                                        .addAllBucketCounts(List.of(2L, 3L)))
                                .setPositive(ExponentialHistogramDataPoint.Buckets.newBuilder()
                                        .setOffset(4)
                                        .addAllBucketCounts(List.of(4L, 0L))))));

        assertThat(mapped.signals().get(0).metricMeaning())
                .isEqualTo(new MetricMeaning(
                        MetricMeaning.Temporality.CUMULATIVE,
                        true,
                        TS - 1,
                        new MetricMeaning.Histogram(
                                null,
                                List.of(-4.0, -Math.pow(2, 1.5), -2.0, 0.0, 4.0, Math.pow(2, 2.5), 8.0),
                                List.of(0L, 3L, 2L, 1L, 0L, 4L, 0L, 0L))));
    }
}
