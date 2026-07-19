package com.traya.gateway;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.traya.schema.avro.ChangeType;
import com.traya.telemetry.ChangeEvents;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Change-event ingestion (ARCHITECTURE §7.1): deploy hooks, CI, config and
 * flag changes. Precious, low-volume signal — never load-shed. Field names
 * are snake_case per the published API contract.
 */
@RestController
class ChangeEventController {

    record ChangeEventRequest(
            String service,
            @JsonProperty("event_type") String eventType,
            String version,
            Map<String, String> payload,
            @JsonProperty("occurred_at") String occurredAt,
            @JsonProperty("idempotency_key") String idempotencyKey) {}

    record ChangeEventResponse(String id, String status) {}

    private final SignalKafkaPublisher publisher;

    ChangeEventController(SignalKafkaPublisher publisher) {
        this.publisher = publisher;
    }

    @PostMapping("/api/v1/events")
    Mono<ResponseEntity<ChangeEventResponse>> ingest(
            @RequestBody ChangeEventRequest request, ServerWebExchange exchange) {
        String tenant = TenantAuthWebFilter.tenant(exchange);
        requireNonBlank(request.service(), "service");
        requireNonBlank(request.eventType(), "event_type");
        requireNonBlank(request.occurredAt(), "occurred_at");
        ChangeType type = parseType(request.eventType());
        long occurredAtMillis = parseOccurredAt(request.occurredAt());
        String idempotencyKey =
                request.idempotencyKey() != null && !request.idempotencyKey().isBlank()
                        ? request.idempotencyKey()
                        : ChangeEvents.idempotencyKey(
                                tenant, request.service(), request.eventType(), request.version(), occurredAtMillis);

        var avro = com.traya.schema.avro.ChangeEvent.newBuilder()
                .setTenantId(tenant)
                .setServiceName(request.service())
                .setEventType(type)
                .setVersion(request.version())
                .setPayload(request.payload() == null ? Map.of() : request.payload())
                .setOccurredAtEpochMillis(occurredAtMillis)
                .setIdempotencyKey(idempotencyKey)
                .build();

        return publisher
                .publishChange(tenant, request.service(), avro)
                .thenReturn(ResponseEntity.status(HttpStatus.ACCEPTED)
                        .body(new ChangeEventResponse(ChangeEvents.idFor(idempotencyKey), "accepted")));
    }

    private static ChangeType parseType(String eventType) {
        try {
            return ChangeType.valueOf(eventType.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("event_type must be one of deploy|config|infra|flag|app");
        }
    }

    private static long parseOccurredAt(String occurredAt) {
        try {
            return Instant.parse(occurredAt).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("occurred_at must be ISO-8601, e.g. 2026-01-16T10:00:00Z");
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
