package com.traya.intelligence.notify;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Decides which incident events reach a human.
 *
 * <p>Traya's whole claim is that one failure produces one incident rather than
 * forty alerts, and that has to hold on the way out too. Only lifecycle
 * transitions notify; {@code UPDATED} — the signal-attach firehose — never
 * does, which is the deduplication.
 *
 * <p>Suppression silences notification only. The incident still opens, still
 * correlates, still analyses; nobody is paged for it.
 */
@Component
class NotificationPolicy {

    private static final Set<String> NOTIFIABLE = Set.of("OPENED", "ANALYZED", "ACKNOWLEDGED", "RESOLVED", "REOPENED");

    private final JdbcTemplate jdbc;

    NotificationPolicy(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean notifiable(String kind) {
        return NOTIFIABLE.contains(kind);
    }

    /**
     * Whether a maintenance window covers this incident at this instant. A
     * suppression with no service name covers the whole tenant.
     */
    boolean suppressed(String tenantId, String incidentId, long atMillis) {
        Timestamp at = new Timestamp(atMillis);
        Long matches = jdbc.queryForObject(
                "SELECT count(*) FROM suppressions s WHERE s.tenant_id = ? AND ? BETWEEN s.starts_at AND s.ends_at"
                        + " AND (s.service_name IS NULL OR s.service_name IN ("
                        + "   SELECT sv.name FROM incident_services isv"
                        + "   JOIN services sv ON sv.id = isv.service_id WHERE isv.incident_id = ?))",
                Long.class,
                tenantId,
                at,
                incidentId);
        return matches != null && matches > 0;
    }

    List<String> affectedServices(String incidentId) {
        return jdbc.queryForList(
                "SELECT s.name FROM incident_services isv JOIN services s ON s.id = isv.service_id"
                        + " WHERE isv.incident_id = ? ORDER BY isv.role, s.name",
                String.class,
                incidentId);
    }
}
