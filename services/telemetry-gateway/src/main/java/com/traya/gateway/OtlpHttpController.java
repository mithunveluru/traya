package com.traya.gateway;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** OTLP/HTTP binary-protobuf receiver, one endpoint per signal per the OTLP spec. */
@RestController
class OtlpHttpController {

    private static final String PROTOBUF = "application/x-protobuf";

    private final IngestService ingest;

    OtlpHttpController(IngestService ingest) {
        this.ingest = ingest;
    }

    @PostMapping(value = "/v1/metrics", consumes = PROTOBUF, produces = PROTOBUF)
    Mono<ResponseEntity<byte[]>> metrics(@RequestBody byte[] body, ServerWebExchange exchange)
            throws InvalidProtocolBufferException {
        var mapped = OtlpSignalMapper.fromMetrics(
                ExportMetricsServiceRequest.parseFrom(body), TenantAuthWebFilter.tenant(exchange));
        return respond(mapped, rejected -> ExportMetricsServiceResponse.newBuilder()
                .setPartialSuccess(io.opentelemetry.proto.collector.metrics.v1.ExportMetricsPartialSuccess.newBuilder()
                        .setRejectedDataPoints(rejected))
                .build());
    }

    @PostMapping(value = "/v1/logs", consumes = PROTOBUF, produces = PROTOBUF)
    Mono<ResponseEntity<byte[]>> logs(@RequestBody byte[] body, ServerWebExchange exchange)
            throws InvalidProtocolBufferException {
        var mapped = OtlpSignalMapper.fromLogs(
                ExportLogsServiceRequest.parseFrom(body), TenantAuthWebFilter.tenant(exchange));
        return respond(mapped, rejected -> ExportLogsServiceResponse.newBuilder()
                .setPartialSuccess(io.opentelemetry.proto.collector.logs.v1.ExportLogsPartialSuccess.newBuilder()
                        .setRejectedLogRecords(rejected))
                .build());
    }

    @PostMapping(value = "/v1/traces", consumes = PROTOBUF, produces = PROTOBUF)
    Mono<ResponseEntity<byte[]>> traces(@RequestBody byte[] body, ServerWebExchange exchange)
            throws InvalidProtocolBufferException {
        var mapped = OtlpSignalMapper.fromTraces(
                ExportTraceServiceRequest.parseFrom(body), TenantAuthWebFilter.tenant(exchange));
        return respond(mapped, rejected -> ExportTraceServiceResponse.newBuilder()
                .setPartialSuccess(io.opentelemetry.proto.collector.trace.v1.ExportTracePartialSuccess.newBuilder()
                        .setRejectedSpans(rejected))
                .build());
    }

    private interface ResponseFactory {
        Message response(long rejected);
    }

    private Mono<ResponseEntity<byte[]>> respond(OtlpSignalMapper.Mapped mapped, ResponseFactory factory) {
        return ingest.ingest(mapped.signals()).map(summary -> {
            long rejected = mapped.dropped() + summary.shed();
            // everything shed means the sender should back off and retry
            if (!mapped.signals().isEmpty() && summary.accepted() == 0 && summary.shed() > 0) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header("Retry-After", "5")
                        .body(factory.response(rejected).toByteArray());
            }
            return ResponseEntity.ok(factory.response(rejected).toByteArray());
        });
    }
}
