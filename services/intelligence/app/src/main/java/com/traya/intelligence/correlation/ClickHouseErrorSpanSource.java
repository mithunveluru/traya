package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Groups error spans by service and hop in the blast window. */
@Component
class ClickHouseErrorSpanSource implements ErrorSpanSource {

    private final JdbcTemplate clickhouse;

    ClickHouseErrorSpanSource(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = clickhouse;
    }

    @Override
    public List<ErrorSpanGroup> errorSpans(String tenantId, Set<String> services, long fromMillis, long toMillis) {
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
        // epoch millis: the jdbc driver mangles Timestamp params in SELECTs
        args[i++] = fromMillis;
        args[i] = toMillis;
        return clickhouse.query(
                // epoch millis both ways: getTimestamp() re-interprets UTC wall time in the jvm zone
                "SELECT service_name, name, count() AS errors, toUnixTimestamp64Milli(min(ts)) AS first_seen"
                        + " FROM spans FINAL"
                        + " WHERE tenant_id = ? AND status_code = 'ERROR'"
                        + " AND service_name IN (" + placeholders + ")"
                        + " AND ts BETWEEN fromUnixTimestamp64Milli(?) AND fromUnixTimestamp64Milli(?)"
                        + " GROUP BY service_name, name",
                (rs, rowNum) -> new ErrorSpanGroup(
                        rs.getString("service_name"),
                        rs.getString("name"),
                        rs.getLong("errors"),
                        rs.getLong("first_seen")),
                args);
    }
}
