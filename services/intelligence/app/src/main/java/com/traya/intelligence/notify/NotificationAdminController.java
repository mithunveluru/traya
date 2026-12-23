package com.traya.intelligence.notify;

import com.traya.intelligence.AuthContext;
import java.net.URI;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where notifications go, and when they should not. Internal surface; api-bff
 * requires the admin role before forwarding.
 */
@RestController
class NotificationAdminController {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_DELIVERY_PAGE = 100;

    record WebhookRequest(String url, String secret) {}

    record SuppressionRequest(String service, String reason, String startsAt, String endsAt) {}

    private final JdbcTemplate jdbc;

    NotificationAdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostMapping("/api/v1/webhooks")
    Map<String, Object> createWebhook(@RequestBody WebhookRequest request, Authentication auth) {
        String url = validUrl(request.url());
        String tenant = AuthContext.tenant(auth);
        String id = "whk_" + HexFormat.of().toHexDigits(RANDOM.nextLong(), 12);
        jdbc.update(
                "INSERT INTO webhooks (id, tenant_id, url, secret) VALUES (?, ?, ?, ?)"
                        + " ON CONFLICT (tenant_id, url) DO UPDATE SET secret = EXCLUDED.secret, enabled = true",
                id,
                tenant,
                url,
                request.secret());
        return Map.of(
                "id",
                jdbc.queryForObject(
                        "SELECT id FROM webhooks WHERE tenant_id = ? AND url = ?", String.class, tenant, url));
    }

    @GetMapping("/api/v1/webhooks")
    Map<String, Object> listWebhooks(Authentication auth) {
        // the secret is write-only, listing it would leak the signing key
        return Map.of(
                "data",
                jdbc.queryForList(
                        "SELECT id, url, enabled, created_at FROM webhooks WHERE tenant_id = ? ORDER BY created_at",
                        AuthContext.tenant(auth)));
    }

    @DeleteMapping("/api/v1/webhooks/{id}")
    ResponseEntity<Void> disableWebhook(@PathVariable String id, Authentication auth) {
        int updated = jdbc.update(
                "UPDATE webhooks SET enabled = false WHERE id = ? AND tenant_id = ?", id, AuthContext.tenant(auth));
        return updated > 0
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    @PostMapping("/api/v1/suppressions")
    Map<String, Object> createSuppression(@RequestBody SuppressionRequest request, Authentication auth) {
        if (request.reason() == null || request.reason().isBlank()) {
            throw new IllegalArgumentException("reason is required");
        }
        Instant startsAt = instant(request.startsAt(), "startsAt");
        Instant endsAt = instant(request.endsAt(), "endsAt");
        if (!endsAt.isAfter(startsAt)) {
            throw new IllegalArgumentException("endsAt must be after startsAt");
        }
        String id = "sup_" + HexFormat.of().toHexDigits(RANDOM.nextLong(), 12);
        jdbc.update(
                "INSERT INTO suppressions (id, tenant_id, service_name, reason, starts_at, ends_at, created_by)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                id,
                AuthContext.tenant(auth),
                request.service(),
                request.reason(),
                Timestamp.from(startsAt),
                Timestamp.from(endsAt),
                AuthContext.actor(auth));
        return Map.of("id", id);
    }

    @GetMapping("/api/v1/suppressions")
    Map<String, Object> listSuppressions(Authentication auth) {
        return Map.of(
                "data",
                jdbc.queryForList(
                        "SELECT id, service_name, reason, starts_at, ends_at, created_by FROM suppressions"
                                + " WHERE tenant_id = ? ORDER BY starts_at DESC",
                        AuthContext.tenant(auth)));
    }

    @DeleteMapping("/api/v1/suppressions/{id}")
    ResponseEntity<Void> deleteSuppression(@PathVariable String id, Authentication auth) {
        int deleted =
                jdbc.update("DELETE FROM suppressions WHERE id = ? AND tenant_id = ?", id, AuthContext.tenant(auth));
        return deleted > 0
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    /** The delivery log: why a notification did or did not arrive. */
    @GetMapping("/api/v1/deliveries")
    Map<String, Object> listDeliveries(
            Authentication auth,
            @RequestParam(required = false) String incident,
            @RequestParam(defaultValue = "25") int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, webhook_id, incident_id, kind, status, attempts, next_attempt_at, last_error,"
                        + " delivered_at, created_at FROM webhook_deliveries WHERE tenant_id = ?");
        List<Object> args = new java.util.ArrayList<>();
        args.add(AuthContext.tenant(auth));
        if (incident != null) {
            sql.append(" AND incident_id = ?");
            args.add(incident);
        }
        sql.append(" ORDER BY created_at DESC LIMIT ?");
        args.add(Math.min(Math.max(limit, 1), MAX_DELIVERY_PAGE));
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("data", rows);
        return body;
    }

    private static String validUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        URI uri = URI.create(url);
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException("url must be http or https");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("url must have a host");
        }
        return url;
    }

    private static Instant instant(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be an ISO-8601 instant");
        }
    }
}
