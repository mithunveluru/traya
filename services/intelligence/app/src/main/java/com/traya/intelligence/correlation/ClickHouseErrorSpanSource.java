package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Failed spans in the blast window, counted where the failure began: a span whose own child failed is only passing it
 * on, and a failed call counts against the service that was called.
 */
@Component
class ClickHouseErrorSpanSource implements ErrorSpanSource {

    // epoch millis both ways: the jdbc driver mangles Timestamp params and re-interprets UTC wall time
    private static final String IN_WINDOW = " tenant_id = :tenant AND ts BETWEEN fromUnixTimestamp64Milli(:from)"
            + " AND fromUnixTimestamp64Milli(:to)";

    private static final String FAILED = "SELECT service_name, name, ts, trace_id, span_id, parent_span_id,"
            + " lower(attributes['span.kind']) AS kind,"
            + " coalesce(nullIf(attributes['db.system.name'], ''), attributes['db.system']) AS db,"
            // the names the dependency graph uses
            + " multiIf(attributes['peer.service'] != '', attributes['peer.service'],"
            + " db != '', concat('db:', db), '') AS peer,"
            + " if(kind IN ('client', 'producer'), coalesce(nullIf(attributes['server.address'], ''),"
            + " attributes['net.peer.name']), '') AS address"
            + " FROM spans FINAL WHERE" + IN_WINDOW + " AND status_code = 'ERROR' AND service_name IN (:services)";

    private static final String CHILDREN = "SELECT trace_id, parent_span_id, max(status_code = 'ERROR') AS failed,"
            + " groupUniqArray(toString(service_name)) AS services FROM spans WHERE" + IN_WINDOW
            + " AND (trace_id, parent_span_id) IN (SELECT trace_id, span_id FROM failed)"
            + " GROUP BY trace_id, parent_span_id";

    private static final String PARENTS = "SELECT trace_id, span_id, toString(any(service_name)) AS service FROM spans"
            + " WHERE" + IN_WINDOW + " AND (trace_id, span_id) IN (SELECT trace_id, parent_span_id FROM failed)"
            + " GROUP BY trace_id, span_id";

    /** Where calls of the same name go when they work, for a callee that is too broken to send a span. */
    private static final String USUAL = "SELECT call.service_name AS service_name, call.name AS name,"
            + " toString(any(answer.service_name)) AS service FROM spans AS answer INNER JOIN ("
            + "SELECT service_name, name, trace_id, span_id FROM spans WHERE" + IN_WINDOW
            + " AND status_code != 'ERROR' AND (service_name, name) IN (SELECT service_name, name FROM failed)"
            + " LIMIT 200 BY service_name, name) AS call"
            + " ON answer.trace_id = call.trace_id AND answer.parent_span_id = call.span_id"
            + " WHERE answer.tenant_id = :tenant AND answer.ts BETWEEN fromUnixTimestamp64Milli(:from)"
            + " AND fromUnixTimestamp64Milli(:to) AND answer.service_name != call.service_name"
            + " GROUP BY call.service_name, call.name HAVING uniqExact(answer.service_name) = 1";

    private static final String ORIGINS = "WITH failed AS (" + FAILED + "), calls AS ("
            + "SELECT toString(f.service_name) AS own, toString(f.name) AS span_name, f.ts AS at,"
            // a span without a kind is a call if it was made from inside its own service
            + " f.kind IN ('client', 'producer') OR (f.kind = '' AND (f.peer != '' OR parent.service = own))"
            + " AS is_call,"
            + " if(is_call, coalesce(nullIf(arrayFirst(s -> s != own, children.services), ''), nullIf(f.peer, ''),"
            + " nullIf(usual.service, ''), f.address), '') AS callee"
            + " FROM failed AS f"
            + " LEFT JOIN (" + CHILDREN + ") AS children"
            + " ON children.trace_id = f.trace_id AND children.parent_span_id = f.span_id"
            + " LEFT JOIN (" + PARENTS + ") AS parent"
            + " ON parent.trace_id = f.trace_id AND parent.span_id = f.parent_span_id"
            + " LEFT JOIN (" + USUAL + ") AS usual"
            + " ON usual.service_name = f.service_name AND usual.name = f.name"
            + " WHERE children.failed = 0)"
            + " SELECT if(callee = '', own, callee) AS service, if(callee = '', '', own) AS caller, span_name,"
            + " count() AS errors, toUnixTimestamp64Milli(min(at)) AS first_seen"
            + " FROM calls GROUP BY service, caller, span_name";

    private final NamedParameterJdbcTemplate clickhouse;

    ClickHouseErrorSpanSource(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = new NamedParameterJdbcTemplate(clickhouse);
    }

    @Override
    public List<ErrorSpanGroup> errorSpans(String tenantId, Set<String> services, long fromMillis, long toMillis) {
        if (services.isEmpty()) {
            return List.of();
        }
        return clickhouse.query(
                ORIGINS,
                Map.of("tenant", tenantId, "services", services, "from", fromMillis, "to", toMillis),
                (rs, rowNum) -> new ErrorSpanGroup(
                        rs.getString("service"),
                        rs.getString("caller"),
                        rs.getString("span_name"),
                        rs.getLong("errors"),
                        rs.getLong("first_seen")));
    }
}
