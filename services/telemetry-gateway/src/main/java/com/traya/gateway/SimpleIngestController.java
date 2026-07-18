package com.traya.gateway;

import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** Thin JSON ingest for testing and demos; OTLP is the real integration surface. */
@RestController
class SimpleIngestController {

    record SignalDto(
            String serviceName,
            String serviceVersion,
            String name,
            long timestampUnixNano,
            Double value,
            String body,
            Map<String, String> attributes,
            String traceId,
            String spanId,
            String parentSpanId,
            Long durationNanos,
            String statusCode) {

        Signal toSignal(SignalType type, String tenantId) {
            return Signal.builder()
                    .tenantId(tenantId)
                    .serviceName(serviceName)
                    .serviceVersion(serviceVersion)
                    .type(type)
                    .name(name == null && type == SignalType.LOG ? "log" : name)
                    .timestampUnixNano(timestampUnixNano)
                    .value(value)
                    .body(body)
                    .attributes(attributes)
                    .traceId(traceId)
                    .spanId(spanId)
                    .parentSpanId(parentSpanId)
                    .durationNanos(durationNanos)
                    .statusCode(statusCode)
                    .build();
        }
    }

    record IngestResponse(int accepted, int shed) {}

    private final IngestService ingest;

    SimpleIngestController(IngestService ingest) {
        this.ingest = ingest;
    }

    @PostMapping("/telemetry/{type}")
    Mono<ResponseEntity<IngestResponse>> ingest(
            @PathVariable String type, @RequestBody List<SignalDto> dtos, ServerWebExchange exchange) {
        SignalType signalType =
                switch (type) {
                    case "metrics" -> SignalType.METRIC;
                    case "logs" -> SignalType.LOG;
                    case "traces" -> SignalType.TRACE;
                    default -> throw new IllegalArgumentException("unknown telemetry type: " + type);
                };
        String tenant = TenantAuthWebFilter.tenant(exchange);
        List<Signal> signals =
                dtos.stream().map(dto -> dto.toSignal(signalType, tenant)).toList();
        return ingest.ingest(signals).map(summary -> {
            var body = new IngestResponse(summary.accepted(), summary.shed());
            if (!signals.isEmpty() && summary.accepted() == 0 && summary.shed() > 0) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
            }
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
        });
    }
}
