package com.traya.intelligence.incident;

import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The incident's event-sourced timeline. Sequence numbers are allocated from
 * the existing rows in the same statement, so concurrent appends cannot
 * collide on {@code (incident_id, seq)}.
 */
@Component
public class IncidentTimeline {

    private final JdbcTemplate jdbc;

    IncidentTimeline(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Appends one timeline entry.
     *
     * @param incidentId incident the entry belongs to
     * @param tsMillis when the entry happened, not when it was written
     * @param type entry kind, rendered verbatim in the UI and postmortem
     * @param service service the entry concerns, or null for incident-wide entries
     * @param detail human-readable description
     */
    public void append(String incidentId, long tsMillis, String type, String service, String detail) {
        jdbc.update(
                "INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail)"
                        + " SELECT ?, coalesce(max(seq), 0) + 1, ?, ?, ?, ? FROM incident_events WHERE incident_id = ?",
                incidentId,
                new Timestamp(tsMillis),
                type,
                service,
                detail,
                incidentId);
    }
}
