package com.traya.gateway;

import com.google.protobuf.InvalidProtocolBufferException;
import org.apache.kafka.common.KafkaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;

@RestControllerAdvice
@Order(-2)
class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler({
        IllegalArgumentException.class,
        InvalidProtocolBufferException.class,
        ServerWebInputException.class
    })
    ResponseEntity<ApiError> badRequest(Exception e, ServerWebExchange exchange) {
        return envelope(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", e.getMessage(), exchange);
    }

    @ExceptionHandler(KafkaException.class)
    ResponseEntity<ApiError> kafkaUnavailable(KafkaException e, ServerWebExchange exchange) {
        log.error("kafka publish failed", e);
        return envelope(
                HttpStatus.SERVICE_UNAVAILABLE, "KAFKA_UNAVAILABLE", "telemetry backbone unavailable", exchange);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> internal(Exception e, ServerWebExchange exchange) {
        log.error("unhandled ingest error", e);
        return envelope(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "internal error", exchange);
    }

    private ResponseEntity<ApiError> envelope(
            HttpStatus status, String code, String message, ServerWebExchange exchange) {
        String requestId = exchange.getResponse().getHeaders().getFirst(RequestIdWebFilter.HEADER);
        return ResponseEntity.status(status).body(ApiError.of(code, message == null ? code : message, requestId));
    }
}
