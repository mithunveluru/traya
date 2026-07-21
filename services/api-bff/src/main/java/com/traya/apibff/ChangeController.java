package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The read side of the change log — "what changed recently", the first thing
 * an engineer checks during an incident. Ingestion is the gateway's
 * {@code POST /api/v1/events}; this serves the same rows back, tenant-scoped
 * from the token.
 */
@RestController
class ChangeController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LIMIT = 100;

    private final JdbcTemplate jdbc;

    ChangeController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/v1/changes")
    Map<String, Object> list(
            Authentication auth,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String since,
            @RequestParam(defaultValue = "20") int limit) {
        String tenant = AuthContext.tenant(auth);
        StringBuilder where = new StringBuilder("WHERE e.tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(tenant);
        if (service != null) {
            where.append(" AND s.name = ?");
            args.add(service);
        }
        if (type != null) {
            where.append(" AND e.event_type = ?");
            args.add(type);
        }
        if (since != null) {
            where.append(" AND e.occurred_at >= ?");
            args.add(Timestamp.from(Instant.parse(since)));
        }
        args.add(Math.min(Math.max(limit, 1), MAX_LIMIT));

        List<Map<String, Object>> data = jdbc
                .queryForList(
                        "SELECT e.id, s.name AS service, e.event_type, e.version, e.occurred_at, e.payload"
                                + " FROM events e JOIN services s ON e.service_id = s.id " + where
                                + " ORDER BY e.occurred_at DESC LIMIT ?",
                        args.toArray())
                .stream()
                .map(row -> {
                    Map<String, Object> change = new LinkedHashMap<String, Object>();
                    change.put("id", row.get("id"));
                    change.put("service", row.get("service"));
                    change.put("type", row.get("event_type"));
                    change.put("version", row.get("version"));
                    change.put(
                            "occurred_at",
                            ((Timestamp) row.get("occurred_at")).toInstant().toString());
                    change.put("payload", parseJson(String.valueOf(row.get("payload"))));
                    return change;
                })
                .toList();
        return Map.of("data", data);
    }

    private static JsonNode parseJson(String json) {
        try {
            return JSON.readTree(json == null ? "{}" : json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }
}
