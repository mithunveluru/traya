package com.traya.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import com.traya.telemetry.SignalType;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.metrics.v1.Gauge;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import org.junit.jupiter.api.Test;

class OtlpSignalMapperTest {

    private static final long TS = 1_737_045_600_000_000_000L;

    private static Resource resource(String service, String version) {
        Resource.Builder builder = Resource.newBuilder()
                .addAttributes(KeyValue.newBuilder()
                        .setKey("service.name")
                        .setValue(AnyValue.newBuilder().setStringValue(service)));
        if (version != null) {
            builder.addAttributes(KeyValue.newBuilder()
                    .setKey("service.version")
                    .setValue(AnyValue.newBuilder().setStringValue(version)));
        }
        return builder.build();
    }

    @Test
    void mapsGaugeDataPoints() {
        var request = ExportMetricsServiceRequest.newBuilder()
                .addResourceMetrics(ResourceMetrics.newBuilder()
                        .setResource(resource("checkout", "1.2.0"))
                        .addScopeMetrics(ScopeMetrics.newBuilder()
                                .addMetrics(Metric.newBuilder()
                                        .setName("http.server.duration")
                                        .setGauge(Gauge.newBuilder()
                                                .addDataPoints(NumberDataPoint.newBuilder()
                                                        .setTimeUnixNano(TS)
                                                        .setAsDouble(512.0)
                                                        .addAttributes(KeyValue.newBuilder()
                                                                .setKey("http.route")
                                                                .setValue(AnyValue.newBuilder()
                                                                        .setStringValue("/pay"))))))))
                .build();

        var mapped = OtlpSignalMapper.fromMetrics(request, "acme");

        assertThat(mapped.dropped()).isZero();
        assertThat(mapped.signals()).hasSize(1);
        var signal = mapped.signals().get(0);
        assertThat(signal.tenantId()).isEqualTo("acme");
        assertThat(signal.serviceName()).isEqualTo("checkout");
        assertThat(signal.serviceVersion()).isEqualTo("1.2.0");
        assertThat(signal.type()).isEqualTo(SignalType.METRIC);
        assertThat(signal.name()).isEqualTo("http.server.duration");
        assertThat(signal.value()).isEqualTo(512.0);
        assertThat(signal.attributes()).containsEntry("http.route", "/pay");
    }

    @Test
    void dropsZeroTimestampPointsAndCountsThem() {
        var request = ExportMetricsServiceRequest.newBuilder()
                .addResourceMetrics(ResourceMetrics.newBuilder()
                        .setResource(resource("checkout", null))
                        .addScopeMetrics(ScopeMetrics.newBuilder()
                                .addMetrics(Metric.newBuilder()
                                        .setName("bad")
                                        .setGauge(Gauge.newBuilder()
                                                .addDataPoints(NumberDataPoint.newBuilder()
                                                        .setAsDouble(1.0))))))
                .build();

        var mapped = OtlpSignalMapper.fromMetrics(request, "acme");

        assertThat(mapped.signals()).isEmpty();
        assertThat(mapped.dropped()).isEqualTo(1);
    }

    @Test
    void mapsLogWithTraceContextAndSeverity() {
        var request = ExportLogsServiceRequest.newBuilder()
                .addResourceLogs(ResourceLogs.newBuilder()
                        .setResource(resource("payment", null))
                        .addScopeLogs(ScopeLogs.newBuilder()
                                .addLogRecords(LogRecord.newBuilder()
                                        .setTimeUnixNano(TS)
                                        .setSeverityText("ERROR")
                                        .setBody(AnyValue.newBuilder().setStringValue("pool exhausted"))
                                        .setTraceId(ByteString.fromHex("4bf92f3577b34da6a3ce929d0e0e4736"))
                                        .setSpanId(ByteString.fromHex("00f067aa0ba902b7")))))
                .build();

        var mapped = OtlpSignalMapper.fromLogs(request, "acme");

        assertThat(mapped.signals()).hasSize(1);
        var signal = mapped.signals().get(0);
        assertThat(signal.type()).isEqualTo(SignalType.LOG);
        assertThat(signal.body()).isEqualTo("pool exhausted");
        assertThat(signal.traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(signal.spanId()).isEqualTo("00f067aa0ba902b7");
        assertThat(signal.attributes()).containsEntry("severity", "ERROR");
    }

    @Test
    void mapsSpanWithDurationAndStatus() {
        var request = ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder()
                        .setResource(resource("payment", "2.3.1"))
                        .addScopeSpans(ScopeSpans.newBuilder()
                                .addSpans(Span.newBuilder()
                                        .setName("db.query")
                                        .setTraceId(ByteString.fromHex("4bf92f3577b34da6a3ce929d0e0e4736"))
                                        .setSpanId(ByteString.fromHex("00f067aa0ba902b7"))
                                        .setParentSpanId(ByteString.fromHex("b7ad6b7169203331"))
                                        .setStartTimeUnixNano(TS)
                                        .setEndTimeUnixNano(TS + 250_000_000L)
                                        .setStatus(Status.newBuilder().setCode(Status.StatusCode.STATUS_CODE_ERROR)))))
                .build();

        var mapped = OtlpSignalMapper.fromTraces(request, "acme");

        assertThat(mapped.signals()).hasSize(1);
        var signal = mapped.signals().get(0);
        assertThat(signal.type()).isEqualTo(SignalType.TRACE);
        assertThat(signal.name()).isEqualTo("db.query");
        assertThat(signal.durationNanos()).isEqualTo(250_000_000L);
        assertThat(signal.statusCode()).isEqualTo("ERROR");
        assertThat(signal.parentSpanId()).isEqualTo("b7ad6b7169203331");
    }

    private static java.util.Map<String, String> spanAttributes(Span.SpanKind kind) {
        var request = ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder()
                        .setResource(resource("payment", null))
                        .addScopeSpans(ScopeSpans.newBuilder()
                                .addSpans(Span.newBuilder()
                                        .setName("GET")
                                        .setKind(kind)
                                        .setTraceId(ByteString.fromHex("4bf92f3577b34da6a3ce929d0e0e4736"))
                                        .setSpanId(ByteString.fromHex("00f067aa0ba902b7"))
                                        .setStartTimeUnixNano(TS))))
                .build();
        return OtlpSignalMapper.fromTraces(request, "acme").signals().get(0).attributes();
    }

    @Test
    void keepsTheSpanKindAsAnAttribute() {
        assertThat(spanAttributes(Span.SpanKind.SPAN_KIND_SERVER)).containsEntry("span.kind", "server");
        assertThat(spanAttributes(Span.SpanKind.SPAN_KIND_CLIENT)).containsEntry("span.kind", "client");
        assertThat(spanAttributes(Span.SpanKind.SPAN_KIND_INTERNAL)).containsEntry("span.kind", "internal");
        assertThat(spanAttributes(Span.SpanKind.SPAN_KIND_UNSPECIFIED)).doesNotContainKey("span.kind");
    }

    @Test
    void spanWithoutIdsIsDropped() {
        var request = ExportTraceServiceRequest.newBuilder()
                .addResourceSpans(ResourceSpans.newBuilder()
                        .setResource(resource("payment", null))
                        .addScopeSpans(ScopeSpans.newBuilder()
                                .addSpans(Span.newBuilder().setName("orphan").setStartTimeUnixNano(TS))))
                .build();

        var mapped = OtlpSignalMapper.fromTraces(request, "acme");

        assertThat(mapped.signals()).isEmpty();
        assertThat(mapped.dropped()).isEqualTo(1);
    }

    @Test
    void missingServiceNameFallsBackToUnknownService() {
        var request = ExportMetricsServiceRequest.newBuilder()
                .addResourceMetrics(ResourceMetrics.newBuilder()
                        .addScopeMetrics(ScopeMetrics.newBuilder()
                                .addMetrics(Metric.newBuilder()
                                        .setName("m")
                                        .setGauge(Gauge.newBuilder()
                                                .addDataPoints(NumberDataPoint.newBuilder()
                                                        .setTimeUnixNano(TS)
                                                        .setAsInt(7))))))
                .build();

        var mapped = OtlpSignalMapper.fromMetrics(request, "acme");

        assertThat(mapped.signals().get(0).serviceName()).isEqualTo("unknown_service");
        assertThat(mapped.signals().get(0).value()).isEqualTo(7.0);
    }
}
