package com.traya.gateway;

import com.google.protobuf.ByteString;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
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
                    dropped += addNumberPoint(metric.getName(), p, identity, tenantId, out);
                }
            }
            case SUM -> {
                for (NumberDataPoint p : metric.getSum().getDataPointsList()) {
                    dropped += addNumberPoint(metric.getName(), p, identity, tenantId, out);
                }
            }
            case HISTOGRAM -> {
                for (var p : metric.getHistogram().getDataPointsList()) {
                    if (p.getTimeUnixNano() == 0) {
                        dropped++;
                        continue;
                    }
                    Map<String, String> attrs = attributes(p.getAttributesList());
                    out.add(build(
                            metric.getName() + ".count",
                            (double) p.getCount(),
                            p.getTimeUnixNano(),
                            attrs,
                            identity,
                            tenantId));
                    out.add(build(
                            metric.getName() + ".sum", p.getSum(), p.getTimeUnixNano(), attrs, identity, tenantId));
                }
            }
            // ponytail: exponential histograms and summaries dropped until a consumer needs them
            default -> dropped += 1;
        }
        return dropped;
    }

    private static long addNumberPoint(
            String name, NumberDataPoint p, ServiceIdentity identity, String tenantId, List<Signal> out) {
        if (p.getTimeUnixNano() == 0 || name.isBlank()) {
            return 1;
        }
        double value = p.getValueCase() == NumberDataPoint.ValueCase.AS_INT ? p.getAsInt() : p.getAsDouble();
        out.add(build(name, value, p.getTimeUnixNano(), attributes(p.getAttributesList()), identity, tenantId));
        return 0;
    }

    private static Signal build(
            String name,
            double value,
            long timestamp,
            Map<String, String> attrs,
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
