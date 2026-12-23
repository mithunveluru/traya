package com.traya.intelligence.correlation;

import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import java.util.List;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Derives the detector's request series from the stored spans each time it is asked. Nothing is kept between calls,
 * so spans that arrive late or twice are counted right on the next one.
 */
@Component
public class ClickHouseSpanSeriesSource {

    private static final int MAX_DEPENDENCIES = 20;
    // a span is stored under its start but counted when it ends
    private static final long LONG_CALL_MILLIS = 60_000;

    // two threads cost a third less cpu than the default and leave the store free for writes
    private static final String LIMITS = " SETTINGS max_execution_time = 10, max_threads = 2";

    private static final String IN_RANGE =
            " tenant_id = ? AND ts >= fromUnixTimestamp64Milli(?)" + " AND ts < fromUnixTimestamp64Milli(?)";

    // hashes keep the set of span ids small; it is only filled for services that send spans without a kind
    private static final String PARENT_IN_SAME_SERVICE = "cityHash64(service_name, trace_id, parent_span_id) IN ("
            + "SELECT cityHash64(service_name, trace_id, span_id) FROM spans WHERE" + IN_RANGE
            + " AND service_name IN (SELECT service_name FROM spans WHERE" + IN_RANGE
            + " AND NOT has(attributes.keys, 'span.kind')))";

    private static final String CALLS = "SELECT service_name, status_code, duration_ns,"
            + " lower(attributes['span.kind']) AS kind,"
            + " intDiv(toUnixTimestamp64Milli(ts) + intDiv(duration_ns, 1000000), " + SpanSeries.BUCKET_MILLIS
            + ") AS bucket,"
            + " has([attributes['http.response.status_code'], attributes['http.status_code']], '429') AS limited,"
            + " if(kind IN ('client', 'producer'), coalesce("
            + "nullIf(attributes['peer.service'], ''),"
            + " nullIf(attributes['db.system.name'], ''),"
            + " nullIf(attributes['db.system'], ''),"
            + " nullIf(attributes['messaging.system'], ''),"
            + " nullIf(attributes['server.address'], ''),"
            + " nullIf(attributes['net.peer.name'], ''),"
            + " 'unknown'), '') AS dependency"
            + " FROM spans FINAL WHERE" + IN_RANGE
            + " AND (kind IN ('server', 'consumer', 'client', 'producer')"
            + " OR (kind = '' AND (parent_span_id = '' OR NOT " + PARENT_IN_SAME_SERVICE + ")))";

    private static final String BUCKETS = "SELECT service_name, dependency, bucket, count() AS requests,"
            + " countIf(status_code = 'ERROR') AS errors, countIf(limited) AS rate_limited,"
            + " quantile(0.95)(duration_ns) / 1000000 AS p95,"
            + " sum(count()) OVER (PARTITION BY service_name, dependency) AS volume"
            + " FROM (" + CALLS + ") GROUP BY service_name, dependency, bucket";

    private static final String BUSIEST = "SELECT service_name, dependency, bucket, requests, errors, rate_limited, p95"
            + " FROM (SELECT *, dense_rank() OVER (PARTITION BY service_name, dependency = ''"
            + " ORDER BY volume DESC, dependency) AS place FROM (" + BUCKETS + "))"
            + " WHERE place <= " + MAX_DEPENDENCIES
            + LIMITS;

    private final JdbcTemplate clickhouse;

    public ClickHouseSpanSeriesSource(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = clickhouse;
    }

    /** Tenants that sent spans since then. */
    public List<String> tenants(long fromMillis) {
        return clickhouse.queryForList(
                "SELECT DISTINCT tenant_id FROM spans WHERE ts >= fromUnixTimestamp64Milli(?)" + LIMITS,
                String.class,
                fromMillis);
    }

    public List<SeriesZ> seriesStats(String tenantId, long onsetMillis, long lookbackMillis, long nowMillis) {
        long from = onsetMillis - 2 * lookbackMillis;
        long started = from - LONG_CALL_MILLIS;
        List<SpanBucket> buckets = clickhouse.query(
                BUSIEST,
                (rs, rowNum) -> new SpanBucket(
                        rs.getString("service_name"),
                        rs.getString("dependency"),
                        (rs.getLong("bucket") + 1) * SpanSeries.BUCKET_MILLIS,
                        rs.getLong("requests"),
                        rs.getLong("errors"),
                        rs.getLong("rate_limited"),
                        rs.getDouble("p95")),
                tenantId,
                started,
                nowMillis,
                tenantId,
                started,
                nowMillis,
                tenantId,
                started,
                nowMillis);
        return SpanSeries.stats(buckets, onsetMillis, lookbackMillis, nowMillis);
    }
}
