package com.traya.intelligence.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Renders the incident as the receiver sees it. The payload is built once, at
 * planning time, and stored on the delivery row — a retry three minutes later
 * must resend what the transition said, not what the incident has since become.
 */
@Component
class WebhookPayloads {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final String dashboardBaseUrl;

    WebhookPayloads(JdbcTemplate jdbc, @Value("${traya.dashboard.base-url:http://localhost:5173}") String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("traya.dashboard.base-url must not be blank");
        }
        this.jdbc = jdbc;
        this.dashboardBaseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    String render(String incidentId, String kind, Timestamp occurredAt, String detailJson) {
        Map<String, Object> incident = jdbc.queryForMap(
                "SELECT id, title, status, severity, onset_at, resolved_at, acknowledged_at, acknowledged_by,"
                        + " assignee FROM incidents WHERE id = ?",
                incidentId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", kind);
        body.put("occurred_at", occurredAt.toInstant().toString());
        body.put("incident", incidentBody(incidentId, incident));
        body.put("detail", parse(detailJson));
        try {
            return JSON.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("webhook payload is not serializable", e);
        }
    }

    private Map<String, Object> incidentBody(String incidentId, Map<String, Object> incident) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", incident.get("id"));
        body.put("title", incident.get("title"));
        body.put("status", incident.get("status"));
        body.put("severity", incident.get("severity"));
        body.put("onset_at", iso(incident.get("onset_at")));
        body.put("resolved_at", iso(incident.get("resolved_at")));
        body.put("acknowledged_at", iso(incident.get("acknowledged_at")));
        body.put("acknowledged_by", incident.get("acknowledged_by"));
        body.put("assignee", incident.get("assignee"));
        body.put("url", dashboardBaseUrl + "/incidents/" + incidentId);
        body.put("affected_services", affectedServices(incidentId));
        analysis(incidentId).ifPresent(analysis -> {
            JsonNode rca = parse(String.valueOf(analysis.get("candidates")));
            body.put("top_hypothesis", rca.path("topHypothesis").asText(null));
            body.put("confidence", analysis.get("confidence"));
            body.put("confidence_label", rca.path("confidenceLabel").asText(null));
        });
        return body;
    }

    /** Ownership rides along so the receiver knows who to hand it to. */
    private List<Map<String, Object>> affectedServices(String incidentId) {
        return jdbc
                .queryForList(
                        "SELECT s.name, isv.role, o.owner, o.contact FROM incident_services isv"
                                + " JOIN services s ON s.id = isv.service_id"
                                + " LEFT JOIN service_owners o ON o.service_id = s.id"
                                + " WHERE isv.incident_id = ? ORDER BY isv.role, s.name",
                        incidentId)
                .stream()
                .map(row -> {
                    Map<String, Object> service = new LinkedHashMap<String, Object>();
                    service.put("name", row.get("name"));
                    service.put("role", row.get("role"));
                    service.put("owner", row.get("owner"));
                    service.put("contact", row.get("contact"));
                    return service;
                })
                .toList();
    }

    private java.util.Optional<Map<String, Object>> analysis(String incidentId) {
        return jdbc
                .queryForList(
                        "SELECT confidence, candidates FROM analysis_results WHERE incident_id = ?"
                                + " ORDER BY created_at DESC LIMIT 1",
                        incidentId)
                .stream()
                .findFirst();
    }

    private static String iso(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant().toString();
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json == null ? "{}" : json);
        } catch (JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }
}
