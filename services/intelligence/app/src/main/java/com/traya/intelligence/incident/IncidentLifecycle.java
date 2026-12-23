package com.traya.intelligence.incident;

import com.traya.intelligence.notify.IncidentOutbox;
import com.traya.schema.avro.IncidentEventKind;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The human half of an incident's life: acknowledge, assign, annotate,
 * resolve, reopen.
 *
 * <p>Detection opens incidents and the sweep settles them; everything here is
 * a responder acting deliberately. Each transition is one transaction that
 * writes the state, the timeline entry and the outbox event together, so a
 * notification can never describe a change that did not happen.
 *
 * <p>Repeating a transition is a no-op rather than an error — a double-clicked
 * acknowledge must not page anyone twice.
 */
@Component
public class IncidentLifecycle {

    private static final Logger log = LoggerFactory.getLogger(IncidentLifecycle.class);
    private static final int MAX_ANNOTATION_LENGTH = 4_000;

    /** Marks an UPDATED that carries no new telemetry, so analysis does not re-run for it. */
    public static final String LIFECYCLE = "lifecycle";

    private final JdbcTemplate jdbc;
    private final IncidentTimeline timeline;
    private final IncidentOutbox outbox;

    IncidentLifecycle(JdbcTemplate jdbc, IncidentTimeline timeline, IncidentOutbox outbox) {
        this.jdbc = jdbc;
        this.timeline = timeline;
        this.outbox = outbox;
    }

    /**
     * Marks the incident as being worked, so a second responder can see it is
     * already taken.
     *
     * @return false if it was already acknowledged, in which case nothing changed
     */
    @Transactional
    public boolean acknowledge(String tenantId, String incidentId, String actor) {
        Map<String, Object> incident = require(tenantId, incidentId);
        if (incident.get("acknowledged_at") != null) {
            return false;
        }
        if ("resolved".equals(incident.get("status"))) {
            throw new IllegalArgumentException("cannot acknowledge a resolved incident");
        }
        jdbc.update(
                "UPDATE incidents SET acknowledged_at = now(), acknowledged_by = ?, updated_at = now() WHERE id = ?",
                actor,
                incidentId);
        timeline.append(incidentId, System.currentTimeMillis(), "acknowledge", null, "acknowledged by " + actor);
        outbox.record(tenantId, incidentId, IncidentEventKind.ACKNOWLEDGED, Map.of("actor", actor));
        log.info("incident {} acknowledged by {}", incidentId, actor);
        return true;
    }

    /** Assignment is bookkeeping, not an escalation, so it records without notifying. */
    @Transactional
    public void assign(String tenantId, String incidentId, String assignee, String actor) {
        if (assignee == null || assignee.isBlank()) {
            throw new IllegalArgumentException("assignee is required");
        }
        require(tenantId, incidentId);
        jdbc.update("UPDATE incidents SET assignee = ?, updated_at = now() WHERE id = ?", assignee, incidentId);
        timeline.append(incidentId, System.currentTimeMillis(), "assign", null, assignee + " assigned by " + actor);
        outbox.record(
                tenantId,
                incidentId,
                IncidentEventKind.UPDATED,
                Map.of("assignee", assignee, "actor", actor, LIFECYCLE, "true"));
    }

    /** Investigation notes, kept beside the machine-generated timeline they annotate. */
    @Transactional
    public void annotate(String tenantId, String incidentId, String body, String actor) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("annotation body is required");
        }
        if (body.length() > MAX_ANNOTATION_LENGTH) {
            throw new IllegalArgumentException("annotation body exceeds " + MAX_ANNOTATION_LENGTH + " characters");
        }
        require(tenantId, incidentId);
        jdbc.update(
                "INSERT INTO incident_annotations (incident_id, body, created_by) VALUES (?, ?, ?)",
                incidentId,
                body,
                actor);
        timeline.append(incidentId, System.currentTimeMillis(), "note", null, actor + ": " + body);
        outbox.record(tenantId, incidentId, IncidentEventKind.UPDATED, Map.of("note_by", actor, LIFECYCLE, "true"));
    }

    /**
     * Closes the incident by hand. Its series stop holding it open, so a
     * recurrence opens a new incident rather than silently reviving this one.
     *
     * @return false if it was already resolved
     */
    @Transactional
    public boolean resolve(String tenantId, String incidentId, String actor) {
        Map<String, Object> incident = require(tenantId, incidentId);
        if ("resolved".equals(incident.get("status"))) {
            return false;
        }
        jdbc.update(
                "UPDATE incidents SET status = 'resolved', resolved_at = now(), updated_at = now() WHERE id = ?",
                incidentId);
        jdbc.update("UPDATE incident_series SET firing = false WHERE incident_id = ?", incidentId);
        timeline.append(incidentId, System.currentTimeMillis(), "resolve", null, "resolved by " + actor);
        outbox.record(tenantId, incidentId, IncidentEventKind.RESOLVED, Map.of("actor", actor, "manual", "true"));
        log.info("incident {} resolved by {}", incidentId, actor);
        return true;
    }

    /** Reopens a call that turned out to be wrong; analysis picks it up again. */
    @Transactional
    public void reopen(String tenantId, String incidentId, String actor) {
        Map<String, Object> incident = require(tenantId, incidentId);
        if (!"resolved".equals(incident.get("status"))) {
            throw new IllegalArgumentException("only a resolved incident can be reopened");
        }
        jdbc.update(
                "UPDATE incidents SET status = 'open', resolved_at = NULL, updated_at = now() WHERE id = ?",
                incidentId);
        timeline.append(incidentId, System.currentTimeMillis(), "reopen", null, "reopened by " + actor);
        outbox.record(tenantId, incidentId, IncidentEventKind.REOPENED, Map.of("actor", actor));
        log.info("incident {} reopened by {}", incidentId, actor);
    }

    public List<Map<String, Object>> annotations(String tenantId, String incidentId) {
        require(tenantId, incidentId);
        return jdbc.queryForList(
                "SELECT id, body, created_by, created_at FROM incident_annotations"
                        + " WHERE incident_id = ? ORDER BY created_at",
                incidentId);
    }

    /** The tenant filter is the isolation boundary, not the incident id alone. */
    private Map<String, Object> require(String tenantId, String incidentId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, status, acknowledged_at FROM incidents WHERE tenant_id = ? AND id = ?",
                tenantId,
                incidentId);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("No incident " + incidentId + " for tenant " + tenantId);
        }
        return rows.get(0);
    }
}
