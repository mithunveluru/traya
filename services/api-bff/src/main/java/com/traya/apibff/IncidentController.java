package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/** Incident query surface (ARCHITECTURE §7.1/7.2); every query is tenant-scoped from the token. */
@RestController
class IncidentController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LIMIT = 100;

    private final JdbcTemplate jdbc;
    private final JdbcTemplate clickhouse;
    private final RestClient intelligence;

    IncidentController(
            JdbcTemplate jdbc, @Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse, RestClient intelligence) {
        this.jdbc = jdbc;
        this.clickhouse = clickhouse;
        this.intelligence = intelligence;
    }

    @GetMapping("/api/v1/incidents")
    Map<String, Object> list(
            Authentication auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "25") int limit) {
        String tenant = AuthContext.tenant(auth);
        int pageSize = Math.min(Math.max(limit, 1), MAX_LIMIT);
        int offset = decodeCursor(cursor);

        StringBuilder where = new StringBuilder("WHERE i.tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenant));
        if (status != null) {
            where.append(" AND i.status = ?");
            args.add(status);
        }
        if (severity != null) {
            where.append(" AND i.severity = ?");
            args.add(severity);
        }
        if (service != null) {
            where.append(" AND EXISTS (SELECT 1 FROM incident_services isv JOIN services s ON s.id = isv.service_id"
                    + " WHERE isv.incident_id = i.id AND s.name = ?)");
            args.add(service);
        }
        if (from != null) {
            where.append(" AND i.onset_at >= ?");
            args.add(Timestamp.from(Instant.parse(from)));
        }
        if (to != null) {
            where.append(" AND i.onset_at <= ?");
            args.add(Timestamp.from(Instant.parse(to)));
        }
        args.add(pageSize + 1);
        args.add(offset);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT i.id, i.title, i.status, i.severity, i.onset_at, i.acknowledged_at,"
                        + " i.acknowledged_by, i.assignee FROM incidents i " + where
                        + " ORDER BY i.onset_at DESC NULLS LAST, i.id LIMIT ? OFFSET ?",
                args.toArray());
        boolean hasMore = rows.size() > pageSize;
        List<Map<String, Object>> page = hasMore ? rows.subList(0, pageSize) : rows;

        List<Map<String, Object>> data =
                page.stream().map(row -> summary(tenant, row)).toList();
        Map<String, Object> pageInfo = new LinkedHashMap<>();
        pageInfo.put("cursor", hasMore ? encodeCursor(offset + pageSize) : null);
        pageInfo.put("has_more", hasMore);
        return Map.of("data", data, "page", pageInfo);
    }

    @GetMapping("/api/v1/incidents/{id}")
    Map<String, Object> detail(Authentication auth, @PathVariable String id) {
        String tenant = AuthContext.tenant(auth);
        Map<String, Object> incident = requireIncident(tenant, id);
        Map<String, Object> body = summary(tenant, incident);
        latestAnalysis(id).ifPresent(analysis -> {
            body.put("analysis", parseJson(String.valueOf(analysis.get("candidates"))));
            body.put("engine_version", analysis.get("engine_version"));
        });
        return body;
    }

    @GetMapping("/api/v1/incidents/{id}/timeline")
    Map<String, Object> timeline(Authentication auth, @PathVariable String id) {
        requireIncident(AuthContext.tenant(auth), id);
        List<Map<String, Object>> events = jdbc
                .queryForList(
                        "SELECT seq, ts, event_type, service_name, detail FROM incident_events"
                                + " WHERE incident_id = ? ORDER BY seq",
                        id)
                .stream()
                .map(row -> {
                    Map<String, Object> event = new LinkedHashMap<String, Object>();
                    event.put("seq", row.get("seq"));
                    event.put("ts", iso(row.get("ts")));
                    event.put("type", row.get("event_type"));
                    event.put("service", row.get("service_name"));
                    event.put("detail", row.get("detail"));
                    return event;
                })
                .toList();
        return Map.of("incident_id", id, "events", events);
    }

    /** Aligned multi-signal frames for the replay scrubber: 10s buckets over the incident window. */
    @GetMapping("/api/v1/incidents/{id}/replay")
    Map<String, Object> replay(Authentication auth, @PathVariable String id) {
        String tenant = AuthContext.tenant(auth);
        Map<String, Object> incident = requireIncident(tenant, id);
        Instant onset = ((Timestamp) incident.get("onset_at")).toInstant();
        Instant windowFrom = onset.minusSeconds(15 * 60);
        Instant windowTo = incident.get("resolved_at") != null
                ? ((Timestamp) incident.get("resolved_at")).toInstant().plusSeconds(5 * 60)
                : onset.plusSeconds(15 * 60);
        List<String> services = affectedServiceNames(id);
        if (services.isEmpty()) {
            return Map.of("incident_id", id, "series", List.of(), "events", List.of());
        }
        String placeholders = String.join(",", services.stream().map(s -> "?").toList());
        List<Object> args = new ArrayList<>();
        args.add(tenant);
        args.addAll(services);
        args.add(windowFrom.toEpochMilli());
        args.add(windowTo.toEpochMilli());
        List<Map<String, Object>> rows = clickhouse.queryForList(
                "SELECT service_name, name,"
                        + " toUnixTimestamp64Milli(toDateTime64("
                        + "toStartOfInterval(ts, INTERVAL 10 second), 3)) AS bucket,"
                        + " avg(value) AS value FROM metrics FINAL"
                        + " WHERE tenant_id = ? AND service_name IN (" + placeholders + ")"
                        + " AND ts BETWEEN fromUnixTimestamp64Milli(?) AND fromUnixTimestamp64Milli(?)"
                        + " GROUP BY service_name, name, bucket ORDER BY service_name, name, bucket",
                args.toArray());

        Map<String, Map<String, Object>> series = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String key = row.get("service_name") + "|" + row.get("name");
            var entry = series.computeIfAbsent(key, k -> {
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("service", row.get("service_name"));
                s.put("name", row.get("name"));
                s.put("points", new ArrayList<List<Object>>());
                return s;
            });
            @SuppressWarnings("unchecked")
            var points = (List<List<Object>>) entry.get("points");
            points.add(List.of(((Number) row.get("bucket")).longValue(), row.get("value")));
        }
        return Map.of(
                "incident_id", id,
                "window", Map.of("from", windowFrom.toString(), "to", windowTo.toString()),
                "series", series.values(),
                "events", timeline(auth, id).get("events"));
    }

    /** State-changing: proxied to intelligence, which owns control-plane writes. */
    @PostMapping("/api/v1/incidents/{id}/feedback")
    ResponseEntity<Void> feedback(Authentication auth, @PathVariable String id, @RequestBody String body) {
        AuthContext.requireResponder(auth);
        requireIncident(AuthContext.tenant(auth), id);
        intelligence
                .post()
                .uri("/api/v1/incidents/{id}/feedback", id)
                .header("Content-Type", "application/json")
                .body(body)
                .retrieve()
                .toBodilessEntity();
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    private Map<String, Object> summary(String tenant, Map<String, Object> row) {
        String id = String.valueOf(row.get("id"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("title", row.get("title"));
        body.put("status", row.get("status"));
        body.put("severity", row.get("severity"));
        body.put("onset_at", iso(row.get("onset_at")));
        body.put("acknowledged_at", iso(row.get("acknowledged_at")));
        body.put("acknowledged_by", row.get("acknowledged_by"));
        body.put("assignee", row.get("assignee"));
        body.put(
                "affected_services",
                jdbc
                        .queryForList(
                                "SELECT s.name, isv.role FROM incident_services isv"
                                        + " JOIN services s ON s.id = isv.service_id WHERE isv.incident_id = ?",
                                id)
                        .stream()
                        .map(r -> Map.of("name", r.get("name"), "role", r.get("role")))
                        .toList());
        latestAnalysis(id).ifPresent(analysis -> {
            JsonNode rca = parseJson(String.valueOf(analysis.get("candidates")));
            body.put("top_hypothesis", rca.path("topHypothesis").asText(null));
            body.put("confidence", analysis.get("confidence"));
            body.put("confidence_label", rca.path("confidenceLabel").asText(null));
        });
        return body;
    }

    private Map<String, Object> requireIncident(String tenant, String id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, title, status, severity, onset_at, resolved_at, acknowledged_at,"
                        + " acknowledged_by, assignee FROM incidents WHERE tenant_id = ? AND id = ?",
                tenant,
                id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("No incident " + id + " for tenant " + tenant);
        }
        return rows.get(0);
    }

    private java.util.Optional<Map<String, Object>> latestAnalysis(String incidentId) {
        return jdbc
                .queryForList(
                        "SELECT engine_version, confidence, candidates FROM analysis_results"
                                + " WHERE incident_id = ? ORDER BY created_at DESC LIMIT 1",
                        incidentId)
                .stream()
                .findFirst();
    }

    private List<String> affectedServiceNames(String incidentId) {
        return jdbc.queryForList(
                "SELECT s.name FROM incident_services isv JOIN services s ON s.id = isv.service_id"
                        + " WHERE isv.incident_id = ?",
                String.class,
                incidentId);
    }

    private static JsonNode parseJson(String json) {
        try {
            return JSON.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }

    private static String iso(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant().toString();
    }

    private static String encodeCursor(int offset) {
        return Base64.getUrlEncoder().encodeToString(("o=" + offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            return Integer.parseInt(decoded.substring(2));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid cursor");
        }
    }
}
