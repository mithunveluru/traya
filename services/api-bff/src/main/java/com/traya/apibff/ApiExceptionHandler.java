package com.traya.apibff;

import java.util.Map;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

/** The standard error envelope (ARCHITECTURE §7.4). */
@RestControllerAdvice
class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Map<String, String>>> badRequest(IllegalArgumentException e) {
        return envelope(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", e.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<Map<String, Map<String, String>>> notFound(NoSuchElementException e) {
        return envelope(HttpStatus.NOT_FOUND, "INCIDENT_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    ResponseEntity<Map<String, Map<String, String>>> forbidden(
            org.springframework.security.access.AccessDeniedException e) {
        return envelope(HttpStatus.FORBIDDEN, "FORBIDDEN", e.getMessage());
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Map<String, Map<String, String>>> upstream(RestClientException e) {
        log.warn("intelligence call failed: {}", e.toString());
        return envelope(HttpStatus.BAD_GATEWAY, "INTELLIGENCE_UNAVAILABLE", "intelligence tier unavailable");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Map<String, String>>> internal(Exception e) {
        log.error("unhandled api error", e);
        return envelope(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "internal error");
    }

    private ResponseEntity<Map<String, Map<String, String>>> envelope(HttpStatus status, String code, String message) {
        String requestId = MDC.get("request_id");
        return ResponseEntity.status(status)
                .body(Map.of(
                        "error",
                        Map.of(
                                "code", code,
                                "message", message == null ? code : message,
                                "request_id", requestId == null ? "" : requestId)));
    }
}
