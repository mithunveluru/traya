package com.traya.intelligence.correlation;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Reads the control-plane change log; rows appear once #9's ingestion lands. */
@Component
class PostgresChangeEventSource implements ChangeEventSource {

    private final JdbcTemplate jdbc;

    PostgresChangeEventSource(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<ChangeEvent> changesBetween(String tenantId, Set<String> services, long fromMillis, long toMillis) {
        if (services.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", services.stream().map(s -> "?").toList());
        Object[] args = new Object[services.size() + 3];
        args[0] = tenantId;
        int i = 1;
        for (String service : services) {
            args[i++] = service;
        }
        args[i++] = new Timestamp(fromMillis);
        args[i] = new Timestamp(toMillis);
        return jdbc.query(
                "SELECT e.id, s.name AS service, e.event_type, e.version, e.occurred_at"
                        + " FROM events e JOIN services s ON e.service_id = s.id"
                        + " WHERE e.tenant_id = ? AND s.name IN (" + placeholders + ")"
                        + " AND e.occurred_at BETWEEN ? AND ?",
                (rs, rowNum) -> new ChangeEvent(
                        rs.getString("service"),
                        rs.getString("event_type"),
                        rs.getString("version"),
                        rs.getTimestamp("occurred_at").getTime(),
                        rs.getString("id")),
                args);
    }
}
