package com.traya.gateway;

import com.google.protobuf.ByteString;
import com.traya.telemetry.MetricMeaning;
import com.traya.telemetry.MetricMeaning.Histogram;
import com.traya.telemetry.MetricMeaning.Temporality;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Normalizes OTLP export requests into canonical Signals. Data points the
 * model cannot represent (zero timestamps, blank names) are dropped and
 * counted so the OTLP partial-success response can report them.
 */
final class OtlpSignalMapper {

    record Mapped(List<Signal> signals, long dropped) {}

    // stored under the name OpenTracing and Zipkin exporters already use for it
    private static final Map<Span.SpanKind, String> KINDS = Map.of(
            Span.SpanKind.SPAN_KIND_INTERNAL, "internal",
            Span.SpanKind.SPAN_KIND_SERVER, "server",
            Span.SpanKind.SPAN_KIND_CLIENT, "client",
            Span.SpanKind.SPAN_KIND_PRODUCER, "producer",
            Span.SpanKind.SPAN_KIND_CONSUMER, "consumer");

    private OtlpSignalMapper() {}

    static Mapped fromMetrics(ExportMetricsServiceRequest request, String tenantId) {
        List<Signal> signals = new ArrayList<>();
        long dropped = 0;
        for (var resourceMetrics : request.getResourceMetricsList()) {
            ServiceIdentity identity = ServiceIdentity.from(resourceMetrics.getResource());
            for (var scopeMetrics : resourceMetrics.getScopeMetricsList()) {
                for (Metric metric : scopeMetrics.getMetricsList()) {
                    dropped += mapMetric(metric, identity, tenantId, signals);
                }
            }
        }
        return new Mapped(signals, dropped);
    }

    private static long mapMetric(Metric metric, ServiceIdentity identity, String tenantId, List<Signal> out) {
        long dropped = 0;
        switch (metric.getDataCase()) {
            case GAUGE -> {
                for (NumberDataPoint p : metric.getGauge().getDataPointsList()) {
                    dropped += addNumberPoint(metric.getName(), p, null, identity, tenantId, out);
                }
            }
            case SUM -> {
                var sum = metric.getSum();
                for (NumberDataPoint p : sum.getDataPointsList()) {
                    var meaning = meaning(
                            sum.getAggregationTemporality(), sum.getIsMonotonic(), p.getStartTimeUnixNano(), null);
                    dropped += addNumberPoint(metric.getName(), p, meaning, identity, tenantId, out);
                }
            }
            case HISTOGRAM -> {
                var temporality = metric.getHistogram().getAggregationTemporality();
                for (var p : metric.getHistogram().getDataPointsList()) {
                    // bounds that do not fit the counts say nothing about either
                    boolean buckets = p.getBucketCountsCount() == p.getExplicitBoundsCount() + 1;
                    var histogram = new Histogram(
                            p.hasSum() ? p.getSum() : null,
                            buckets ? p.getExplicitBoundsList() : List.of(),
                            buckets ? p.getBucketCountsList() : List.of());
                    dropped += addHistogramPoint(
                            metric.getName(),
                            p.getTimeUnixNano(),
                            p.getCount(),
                            histogram,
                            meaning(temporality, true, p.getStartTimeUnixNano(), histogram),
                            attributes(p.getAttributesList()),
                            identity,
                            tenantId,
                            out);
                }
            }
            case EXPONENTIAL_HISTOGRAM -> {
                var temporality = metric.getExponentialHistogram().getAggregationTemporality();
                for (var p : metric.getExponentialHistogram().getDataPointsList()) {
                    var histogram = explicitBuckets(p);
                    dropped += addHistogramPoint(
                            metric.getName(),
                            p.getTimeUnixNano(),
                            p.getCount(),
                            histogram,
                            meaning(temporality, true, p.getStartTimeUnixNano(), histogram),
                            attributes(p.getAttributesList()),
                            identity,
                            tenantId,
                            out);
                }
            }
            // ponytail: summaries dropped until a consumer needs them
            default -> dropped += 1;
        }
        return dropped;
    }

    private static long addNumberPoint(
            String name,
            NumberDataPoint p,
            MetricMeaning meaning,
            ServiceIdentity identity,
            String tenantId,
            List<Signal> out) {
        if (p.getTimeUnixNano() == 0 || name.isBlank()) {
            return 1;
        }
        double value = p.getValueCase() == NumberDataPoint.ValueCase.AS_INT ? p.getAsInt() : p.getAsDouble();
        out.add(build(
                name, value, p.getTimeUnixNano(), attributes(p.getAttributesList()), meaning, identity, tenantId));
        return 0;
    }

    private static long addHistogramPoint(
            String name,
            long timestamp,
            long count,
            Histogram histogram,
            MetricMeaning meaning,
            Map<String, String> attrs,
            ServiceIdentity identity,
            String tenantId,
            List<Signal> out) {
        if (timestamp == 0) {
            return 1;
        }
        out.add(build(name + ".count", (double) count, timestamp, attrs, meaning, identity, tenantId));
        MetricMeaning sumMeaning = meaning == null
                ? null
                : new MetricMeaning(
                        meaning.temporality(),
                        true,
                        meaning.startUnixNano(),
                        new Histogram(histogram.sum(), List.of(), List.of()));
        double sum = histogram.sum() == null ? 0 : histogram.sum();
        out.add(build(name + ".sum", sum, timestamp, attrs, sumMeaning, identity, tenantId));
        return 0;
    }

    /** Null when the sender did not say how its points add up, which leaves nothing but the value itself. */
    private static MetricMeaning meaning(
            AggregationTemporality temporality, boolean monotonic, long startUnixNano, Histogram histogram) {
        Temporality known =
                switch (temporality) {
                    case AGGREGATION_TEMPORALITY_DELTA -> Temporality.DELTA;
                    case AGGREGATION_TEMPORALITY_CUMULATIVE -> Temporality.CUMULATIVE;
                    default -> null;
                };
        return known == null
                ? null
                : new MetricMeaning(known, monotonic, startUnixNano == 0 ? null : startUnixNano, histogram);
    }

    /** The same buckets with their bounds written out, so nothing after the gateway needs to know the scale. */
    private static Histogram explicitBuckets(ExponentialHistogramDataPoint p) {
        List<Double> bounds = new ArrayList<>();
        List<Long> counts = new ArrayList<>();
        var negative = p.getNegative();
        int negatives = negative.getBucketCountsCount();
        if (negatives > 0) {
            bounds.add(-bound(p.getScale(), negative.getOffset() + negatives));
            counts.add(0L);
        }
        for (int i = negatives - 1; i >= 0; i--) {
            bounds.add(-bound(p.getScale(), negative.getOffset() + i));
            counts.add(negative.getBucketCounts(i));
        }
        bounds.add(p.getZeroThreshold());
        counts.add(p.getZeroCount());
        var positive = p.getPositive();
        if (positive.getBucketCountsCount() > 0) {
            bounds.add(bound(p.getScale(), positive.getOffset()));
            counts.add(0L);
        }
        for (int i = 0; i < positive.getBucketCountsCount(); i++) {
            bounds.add(bound(p.getScale(), positive.getOffset() + i + 1));
            counts.add(positive.getBucketCounts(i));
        }
        counts.add(0L);
        return new Histogram(p.hasSum() ? p.getSum() : null, bounds, counts);
    }

    private static double bound(int scale, int index) {
        return Math.pow(2, Math.scalb((double) index, -scale));
    }

    private static Signal build(
            String name,
            double value,
            long timestamp,
            Map<String, String> attrs,
            MetricMeaning meaning,
            ServiceIdentity identity,
            String tenantId) {
        return Signal.builder()
                .tenantId(tenantId)
                .serviceName(identity.name())
                .serviceVersion(identity.version())
                .type(SignalType.METRIC)
                .name(name)
                .timestampUnixNano(timestamp)
                .value(value)
                .metricMeaning(meaning)
                .attributes(attrs)
                .build();
    }

    static Mapped fromLogs(ExportLogsServiceRequest request, String tenantId) {
        List<Signal> signals = new ArrayList<>();
        long dropped = 0;
        for (var resourceLogs : request.getResourceLogsList()) {
            ServiceIdentity identity = ServiceIdentity.from(resourceLogs.getResource());
            for (var scopeLogs : resourceLogs.getScopeLogsList()) {
                for (LogRecord record : scopeLogs.getLogRecordsList()) {
                    long timestamp =
                            record.getTimeUnixNano() != 0 ? record.getTimeUnixNano() : record.getObservedTimeUnixNano();
                    if (timestamp == 0) {
                        dropped++;
                        continue;
                    }
                    Map<String, String> attrs = attributes(record.getAttributesList());
                    if (!record.getSeverityText().isBlank()) {
                        attrs.put("severity", record.getSeverityText());
                    }
                    signals.add(Signal.builder()
                            .tenantId(tenantId)
                            .serviceName(identity.name())
                            .serviceVersion(identity.version())
                            .type(SignalType.LOG)
                            .name("log")
                            .timestampUnixNano(timestamp)
                            .body(anyValueToString(record.getBody()))
                            .attributes(attrs)
                            .traceId(hexOrNull(record.getTraceId()))
                            .spanId(hexOrNull(record.getSpanId()))
                            .build());
                }
            }
        }
        return new Mapped(signals, dropped);
    }

    static Mapped fromTraces(ExportTraceServiceRequest request, String tenantId) {
        List<Signal> signals = new ArrayList<>();
        long dropped = 0;
        for (var resourceSpans : request.getResourceSpansList()) {
            ServiceIdentity identity = ServiceIdentity.from(resourceSpans.getResource());
            for (var scopeSpans : resourceSpans.getScopeSpansList()) {
                for (Span span : scopeSpans.getSpansList()) {
                    if (span.getStartTimeUnixNano() == 0
                            || span.getTraceId().isEmpty()
                            || span.getSpanId().isEmpty()) {
                        dropped++;
                        continue;
                    }
                    Map<String, String> attrs = attributes(span.getAttributesList());
                    if (KINDS.containsKey(span.getKind())) {
                        attrs.put("span.kind", KINDS.get(span.getKind()));
                    }
                    long duration = Math.max(0, span.getEndTimeUnixNano() - span.getStartTimeUnixNano());
                    signals.add(Signal.builder()
                            .tenantId(tenantId)
                            .serviceName(identity.name())
                            .serviceVersion(identity.version())
                            .type(SignalType.TRACE)
                            .name(span.getName().isBlank() ? "span" : span.getName())
                            .timestampUnixNano(span.getStartTimeUnixNano())
                            .attributes(attrs)
                            .traceId(hexOrNull(span.getTraceId()))
                            .spanId(hexOrNull(span.getSpanId()))
                            .parentSpanId(hexOrNull(span.getParentSpanId()))
                            .durationNanos(duration)
                            .statusCode(statusCode(span))
                            .build());
                }
            }
        }
        return new Mapped(signals, dropped);
    }

    private static String statusCode(Span span) {
        return switch (span.getStatus().getCode()) {
            case STATUS_CODE_OK -> "OK";
            case STATUS_CODE_ERROR -> "ERROR";
            default -> "UNSET";
        };
    }

    private record ServiceIdentity(String name, String version) {
        static ServiceIdentity from(Resource resource) {
            String name = null;
            String version = null;
            for (KeyValue kv : resource.getAttributesList()) {
                if (kv.getKey().equals("service.name")) {
                    name = kv.getValue().getStringValue();
                } else if (kv.getKey().equals("service.version")) {
                    version = kv.getValue().getStringValue();
                }
            }
            // otel sdks default to unknown_service, uninstrumented senders get the same
            return new ServiceIdentity(name == null || name.isBlank() ? "unknown_service" : name, version);
        }
    }

    private static Map<String, String> attributes(List<KeyValue> attributes) {
        Map<String, String> result = new HashMap<>();
        for (KeyValue kv : attributes) {
            result.put(kv.getKey(), anyValueToString(kv.getValue()));
        }
        return result;
    }

    private static String anyValueToString(AnyValue value) {
        return switch (value.getValueCase()) {
            case STRING_VALUE -> value.getStringValue();
            case BOOL_VALUE -> Boolean.toString(value.getBoolValue());
            case INT_VALUE -> Long.toString(value.getIntValue());
            case DOUBLE_VALUE -> Double.toString(value.getDoubleValue());
            case VALUE_NOT_SET -> "";
            default -> value.toString().strip();
        };
    }

    private static String hexOrNull(ByteString bytes) {
        return bytes.isEmpty() ? null : HexFormat.of().formatHex(bytes.toByteArray());
    }
}
