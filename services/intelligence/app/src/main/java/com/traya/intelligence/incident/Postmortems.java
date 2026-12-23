package com.traya.intelligence.incident;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Renders an incident as a postmortem, assembled entirely from what the
 * platform already recorded — timeline, evidence, ranked hypotheses, the
 * changes in the blast window, annotations and the RCA verdict.
 *
 * <p>Nothing here asks a human for input. A postmortem that needs assembling
 * is a postmortem that does not get written.
 */
@Component
public class Postmortems {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    Postmortems(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Renders the postmortem as Markdown.
     *
     * @throws NoSuchElementException if the tenant has no such incident
     */
    public String render(String tenantId, String incidentId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, title, status, severity, onset_at, detected_at, resolved_at, acknowledged_at,"
                        + " acknowledged_by, assignee FROM incidents WHERE tenant_id = ? AND id = ?",
                tenantId,
                incidentId);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("No incident " + incidentId + " for tenant " + tenantId);
        }
        Map<String, Object> incident = rows.get(0);

        StringBuilder out = new StringBuilder();
        out.append("# Postmortem: ").append(incident.get("title")).append("\n\n");
        summary(out, incident);
        impact(out, incidentId);
        rootCause(out, incidentId);
        evidence(out, incidentId);
        changes(out, tenantId, incidentId, incident);
        timeline(out, incidentId);
        annotations(out, incidentId);
        verdict(out, incidentId);
        return out.toString();
    }

    private void summary(StringBuilder out, Map<String, Object> incident) {
        Timestamp onset = (Timestamp) incident.get("onset_at");
        Timestamp resolved = (Timestamp) incident.get("resolved_at");
        out.append("| Field | Value |\n| --- | --- |\n");
        out.append("| Incident | `").append(incident.get("id")).append("` |\n");
        out.append("| Severity | ").append(incident.get("severity")).append(" |\n");
        out.append("| Status | ").append(incident.get("status")).append(" |\n");
        out.append("| Onset | ").append(iso(onset)).append(" |\n");
        out.append("| Detected | ").append(iso(incident.get("detected_at"))).append(" |\n");
        out.append("| Resolved | ").append(iso(resolved)).append(" |\n");
        out.append("| Duration | ").append(duration(onset, resolved)).append(" |\n");
        out.append("| Acknowledged | ")
                .append(
                        incident.get("acknowledged_at") == null
                                ? "never"
                                : iso(incident.get("acknowledged_at")) + " by " + incident.get("acknowledged_by"))
                .append(" |\n");
        out.append("| Assignee | ")
                .append(incident.get("assignee") == null ? "unassigned" : incident.get("assignee"))
                .append(" |\n\n");
    }

    private void impact(StringBuilder out, String incidentId) {
        List<Map<String, Object>> services = jdbc.queryForList(
                "SELECT s.name, isv.role, o.owner, o.contact FROM incident_services isv"
                        + " JOIN services s ON s.id = isv.service_id"
                        + " LEFT JOIN service_owners o ON o.service_id = s.id"
                        + " WHERE isv.incident_id = ? ORDER BY isv.role, s.name",
                incidentId);
        out.append("## Impact\n\n");
        if (services.isEmpty()) {
            out.append("No services were attributed to this incident.\n\n");
            return;
        }
        out.append("| Service | Role | Owner | Contact |\n| --- | --- | --- | --- |\n");
        for (Map<String, Object> service : services) {
            out.append("| ")
                    .append(service.get("name"))
                    .append(" | ")
                    .append(service.get("role"))
                    .append(" | ")
                    .append(service.get("owner") == null ? "unowned" : service.get("owner"))
                    .append(" | ")
                    .append(service.get("contact") == null ? "—" : service.get("contact"))
                    .append(" |\n");
        }
        out.append('\n');
    }

    private void rootCause(StringBuilder out, String incidentId) {
        out.append("## Root cause\n\n");
        latestAnalysis(incidentId)
                .ifPresentOrElse(
                        analysis -> {
                            JsonNode rca = parse(String.valueOf(analysis.get("candidates")));
                            out.append("**")
                                    .append(rca.path("topHypothesis").asText("no hypothesis"))
                                    .append("**\n\n");
                            out.append("Confidence: ")
                                    .append(rca.path("confidenceLabel").asText("unknown"))
                                    .append(" (")
                                    .append(String.format(Locale.ROOT, "%.2f", analysis.get("confidence")))
                                    .append("), engine ")
                                    .append(analysis.get("engine_version"))
                                    .append(".");
                            if (rca.path("competingHypotheses").asBoolean(false)) {
                                out.append(" Hypotheses were competing — treat this conclusion as unsettled.");
                            }
                            out.append("\n\n");
                            JsonNode candidates = rca.path("candidates");
                            if (candidates.isArray() && !candidates.isEmpty()) {
                                out.append("| Candidate | Service | Score |\n| --- | --- | --- |\n");
                                for (JsonNode candidate : candidates) {
                                    JsonNode scored = candidate.path("scored").path("candidate");
                                    out.append("| ")
                                            .append(scored.path("description").asText(""))
                                            .append(" | ")
                                            .append(scored.path("service").asText(""))
                                            .append(" | ")
                                            .append(String.format(
                                                    Locale.ROOT,
                                                    "%.3f",
                                                    candidate
                                                            .path("normalizedScore")
                                                            .asDouble()))
                                            .append(" |\n");
                                }
                                out.append('\n');
                            }
                        },
                        () -> out.append("This incident was never analysed.\n\n"));
    }

    private void evidence(StringBuilder out, String incidentId) {
        List<Map<String, Object>> evidence = jdbc.queryForList(
                "SELECT e.evidence_type, e.detail, e.weight FROM evidence e"
                        + " JOIN analysis_results a ON a.id = e.analysis_id"
                        + " WHERE a.incident_id = ? ORDER BY a.created_at DESC, e.weight DESC",
                incidentId);
        if (evidence.isEmpty()) {
            return;
        }
        out.append("## Evidence\n\n");
        for (Map<String, Object> row : evidence) {
            boolean negative = "negative".equals(row.get("evidence_type"));
            out.append(negative ? "- **Ruled out** — " : "- ")
                    .append(row.get("detail"))
                    .append(" _(")
                    .append(row.get("evidence_type"))
                    .append(", weight ")
                    .append(String.format(Locale.ROOT, "%.2f", row.get("weight")))
                    .append(")_\n");
        }
        out.append('\n');
    }

    /** What changed in the blast window: the question every postmortem opens with. */
    private void changes(StringBuilder out, String tenantId, String incidentId, Map<String, Object> incident) {
        Timestamp onset = (Timestamp) incident.get("onset_at");
        if (onset == null) {
            return;
        }
        // the window is computed here: postgres cannot infer a bind parameter's type under interval arithmetic
        Timestamp windowStart = Timestamp.from(onset.toInstant().minus(Duration.ofHours(1)));
        List<Map<String, Object>> changes = jdbc.queryForList(
                "SELECT s.name, e.event_type, e.version, e.occurred_at FROM events e"
                        + " JOIN services s ON s.id = e.service_id"
                        + " WHERE e.tenant_id = ? AND e.occurred_at BETWEEN ? AND ?"
                        + " AND e.service_id IN (SELECT service_id FROM incident_services WHERE incident_id = ?)"
                        + " ORDER BY e.occurred_at",
                tenantId,
                windowStart,
                onset,
                incidentId);
        if (changes.isEmpty()) {
            return;
        }
        out.append("## Changes in the hour before onset\n\n");
        out.append("| When | Service | Type | Version |\n| --- | --- | --- | --- |\n");
        for (Map<String, Object> change : changes) {
            out.append("| ")
                    .append(iso(change.get("occurred_at")))
                    .append(" | ")
                    .append(change.get("name"))
                    .append(" | ")
                    .append(change.get("event_type"))
                    .append(" | ")
                    .append(change.get("version") == null ? "—" : change.get("version"))
                    .append(" |\n");
        }
        out.append('\n');
    }

    private void timeline(StringBuilder out, String incidentId) {
        List<Map<String, Object>> events = jdbc.queryForList(
                "SELECT ts, event_type, service_name, detail FROM incident_events"
                        + " WHERE incident_id = ? ORDER BY seq",
                incidentId);
        out.append("## Timeline\n\n");
        if (events.isEmpty()) {
            out.append("No timeline entries were recorded.\n\n");
            return;
        }
        for (Map<String, Object> event : events) {
            out.append("- `")
                    .append(iso(event.get("ts")))
                    .append("` **")
                    .append(event.get("event_type"))
                    .append("**");
            if (event.get("service_name") != null) {
                out.append(" (").append(event.get("service_name")).append(')');
            }
            out.append(" — ").append(event.get("detail")).append('\n');
        }
        out.append('\n');
    }

    private void annotations(StringBuilder out, String incidentId) {
        List<Map<String, Object>> notes = jdbc.queryForList(
                "SELECT body, created_by, created_at FROM incident_annotations"
                        + " WHERE incident_id = ? ORDER BY created_at",
                incidentId);
        if (notes.isEmpty()) {
            return;
        }
        out.append("## Responder notes\n\n");
        for (Map<String, Object> note : notes) {
            out.append("- `")
                    .append(iso(note.get("created_at")))
                    .append("` **")
                    .append(note.get("created_by"))
                    .append("** — ")
                    .append(note.get("body"))
                    .append('\n');
        }
        out.append('\n');
    }

    private void verdict(StringBuilder out, String incidentId) {
        List<Map<String, Object>> feedback = jdbc.queryForList(
                "SELECT verdict, comment, created_by FROM rca_feedback WHERE incident_id = ?"
                        + " ORDER BY created_at DESC LIMIT 1",
                incidentId);
        if (feedback.isEmpty()) {
            return;
        }
        Map<String, Object> row = feedback.get(0);
        out.append("## Was the diagnosis right?\n\n");
        out.append("`").append(row.get("verdict")).append("` — recorded by ").append(row.get("created_by"));
        if (row.get("comment") != null) {
            out.append(": ").append(row.get("comment"));
        }
        out.append("\n");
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

    private static String duration(Timestamp onset, Timestamp resolved) {
        if (onset == null || resolved == null) {
            return "ongoing";
        }
        Duration elapsed = Duration.between(onset.toInstant(), resolved.toInstant());
        return elapsed.toHours() + "h " + elapsed.toMinutesPart() + "m " + elapsed.toSecondsPart() + "s";
    }

    private static String iso(Object timestamp) {
        return timestamp == null ? "—" : ((Timestamp) timestamp).toInstant().toString();
    }

    private static JsonNode parse(String json) {
        try {
            return JSON.readTree(json == null ? "{}" : json);
        } catch (JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }
}
