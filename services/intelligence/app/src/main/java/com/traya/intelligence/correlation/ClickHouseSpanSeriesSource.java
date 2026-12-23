package com.traya.intelligence.correlation;

import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Derives the detector's request series from the stored spans. Buckets already read are kept in memory: each call
 * reads the newest ones again and every few minutes all of them, so spans that arrive late or twice end up counted
 * right and the store alone gives the same answer after a restart. Not thread safe, the detection loop is one thread.
 */
@Component
public class ClickHouseSpanSeriesSource {

    private static final int MAX_DEPENDENCIES = 20;
    // a span is stored under its start but counted when it ends
    private static final long LONG_CALL_MILLIS = 60_000;
    // counted back from the tenant's newest span, so a pipeline running behind does not make spans late
    private static final long REREAD_MILLIS = 2 * 60_000;
    private static final long FULL_READ_MILLIS = 5 * 60_000;
    // how long after its parent a span without a kind may end and still be told apart from a request
    private static final long PARENT_MILLIS = 5 * 60_000;
    // past this the busiest dependencies cannot be told from kept buckets, so the tenant is read in full
    private static final int MAX_READ_DEPENDENCIES = 100;
    // for all tenants together, about 70 bytes each
    private static final int MAX_KEPT_BUCKETS = 1_000_000;

    // two threads cost a third less cpu than the default and leave the store free for writes
    private static final String LIMITS = " SETTINGS max_execution_time = 10, max_threads = 2";

    private static final String BUCKET =
            "intDiv(toUnixTimestamp64Milli(ts) + intDiv(duration_ns, 1000000), " + SpanSeries.BUCKET_MILLIS + ")";

    // as prewhere the other columns are read only for spans that match, also with FINAL
    private static final String ENDED_IN_RANGE = " PREWHERE tenant_id = ? AND ts >= fromUnixTimestamp64Milli(?)"
            + " AND ts < fromUnixTimestamp64Milli(?) AND " + BUCKET + " >= ?";

    // hashes keep the set of span ids small; it is only filled for services that send spans without a kind
    private static final String PARENT_IN_SAME_SERVICE = "cityHash64(service_name, trace_id, parent_span_id) IN ("
            + "SELECT cityHash64(service_name, trace_id, span_id) FROM spans" + ENDED_IN_RANGE
            + " WHERE service_name IN (SELECT service_name FROM spans" + ENDED_IN_RANGE
            + " WHERE NOT has(attributes.keys, 'span.kind')))";

    private static final String CALLS = "SELECT service_name, status_code, duration_ns,"
            + " lower(attributes['span.kind']) AS kind,"
            + " " + BUCKET + " AS bucket,"
            + " has([attributes['http.response.status_code'], attributes['http.status_code']], '429') AS limited,"
            + " if(kind IN ('client', 'producer'), coalesce("
            + "nullIf(attributes['peer.service'], ''),"
            + " nullIf(attributes['db.system.name'], ''),"
            + " nullIf(attributes['db.system'], ''),"
            + " nullIf(attributes['messaging.system'], ''),"
            + " nullIf(attributes['server.address'], ''),"
            + " nullIf(attributes['net.peer.name'], ''),"
            + " 'unknown'), '') AS dependency"
            + " FROM spans FINAL" + ENDED_IN_RANGE
            + " WHERE (kind IN ('server', 'consumer', 'client', 'producer')"
            + " OR (kind = '' AND (parent_span_id = '' OR NOT " + PARENT_IN_SAME_SERVICE + ")))";

    private static final String BUCKETS = "SELECT service_name, dependency, bucket, count() AS requests,"
            + " countIf(status_code = 'ERROR') AS errors, countIf(limited) AS rate_limited,"
            + " quantile(0.95)(duration_ns) / 1000000 AS p95,"
            + " sum(count()) OVER (PARTITION BY service_name, dependency) AS volume"
            + " FROM (" + CALLS + ") GROUP BY service_name, dependency, bucket";

    private static final String BUSIEST = "SELECT service_name, dependency, bucket, requests, errors, rate_limited, p95"
            + " FROM (SELECT *, dense_rank() OVER (PARTITION BY service_name, dependency = ''"
            + " ORDER BY volume DESC, dependency) AS place FROM (" + BUCKETS + "))"
            + " WHERE place <= " + (MAX_READ_DEPENDENCIES + 1)
            + LIMITS;

    private record Kept(long readInFullAt, List<SpanBucket> buckets) {}

    private final JdbcTemplate clickhouse;
    private final Map<String, Long> newestEnds = new HashMap<>();
    private final Map<String, Kept> kept = new HashMap<>();

    public ClickHouseSpanSeriesSource(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = clickhouse;
    }

    /** Tenants that sent spans since then. Whatever is kept of the others is dropped. */
    public List<String> tenants(long fromMillis) {
        Map<String, Long> found = new HashMap<>();
        clickhouse.query(
                "SELECT tenant_id, max(toUnixTimestamp64Milli(ts) + intDiv(duration_ns, 1000000)) AS newest_end"
                        + " FROM spans WHERE ts >= fromUnixTimestamp64Milli(?) GROUP BY tenant_id" + LIMITS,
                rs -> {
                    found.put(rs.getString("tenant_id"), rs.getLong("newest_end"));
                },
                fromMillis);
        newestEnds.clear();
        newestEnds.putAll(found);
        kept.keySet().retainAll(found.keySet());
        return List.copyOf(found.keySet());
    }

    public List<SeriesZ> seriesStats(String tenantId, long onsetMillis, long lookbackMillis, long nowMillis) {
        // without a span since the onset there is nothing to judge
        if (newestEnds.getOrDefault(tenantId, Long.MAX_VALUE) < onsetMillis) {
            return List.of();
        }
        long from =
                onsetMillis - Math.max(lookbackMillis, RedisSeriesStatsSource.SPARSE_REACH_MILLIS) - LONG_CALL_MILLIS;
        long started = Math.floorDiv(from, SpanSeries.BUCKET_MILLIS) * SpanSeries.BUCKET_MILLIS;
        List<SpanBucket> buckets = refreshed(tenantId, started, nowMillis);
        if (buckets == null) {
            buckets = readInFull(tenantId, started, nowMillis);
        }
        return SpanSeries.stats(busiest(buckets), onsetMillis, lookbackMillis, nowMillis);
    }

    /** The kept buckets with the newest read again; null when only a full read will do. */
    private List<SpanBucket> refreshed(String tenantId, long started, long now) {
        Kept old = kept.get(tenantId);
        if (old == null || now - old.readInFullAt() >= FULL_READ_MILLIS) {
            return null;
        }
        long newest = old.buckets().stream()
                .mapToLong(SpanBucket::endMillis)
                .filter(end -> end - SpanSeries.BUCKET_MILLIS <= now)
                .max()
                .orElse(started);
        long closed = Math.max(started, newest - REREAD_MILLIS);
        List<SpanBucket> read = read(tenantId, started, now, closed);
        if (dependenciesCutOff(read)) {
            return null;
        }
        List<SpanBucket> buckets = Stream.concat(
                        old.buckets().stream().filter(b -> b.endMillis() > started && b.endMillis() <= closed),
                        read.stream())
                .toList();
        keep(tenantId, new Kept(old.readInFullAt(), buckets));
        return buckets;
    }

    private List<SpanBucket> readInFull(String tenantId, long started, long now) {
        List<SpanBucket> buckets = read(tenantId, started, now, started);
        if (dependenciesCutOff(buckets)) {
            kept.remove(tenantId);
        } else {
            keep(tenantId, new Kept(now, buckets));
        }
        return buckets;
    }

    private void keep(String tenantId, Kept buckets) {
        kept.remove(tenantId);
        int others = kept.values().stream().mapToInt(k -> k.buckets().size()).sum();
        if (others + buckets.buckets().size() <= MAX_KEPT_BUCKETS) {
            kept.put(tenantId, buckets);
        }
    }

    /** Buckets that end after {@code closed}, from spans that started since {@code started}. */
    private List<SpanBucket> read(String tenantId, long started, long now, long closed) {
        long bucket = closed / SpanSeries.BUCKET_MILLIS;
        long parentBucket = bucket - PARENT_MILLIS / SpanSeries.BUCKET_MILLIS;
        Map<String, String> names = new HashMap<>();
        return clickhouse.query(
                BUSIEST,
                (rs, rowNum) -> new SpanBucket(
                        names.computeIfAbsent(rs.getString("service_name"), name -> name),
                        names.computeIfAbsent(rs.getString("dependency"), name -> name),
                        (rs.getLong("bucket") + 1) * SpanSeries.BUCKET_MILLIS,
                        rs.getLong("requests"),
                        rs.getLong("errors"),
                        rs.getLong("rate_limited"),
                        rs.getDouble("p95")),
                tenantId,
                started,
                now,
                bucket,
                tenantId,
                started,
                now,
                parentBucket,
                tenantId,
                started,
                now,
                bucket);
    }

    private static boolean dependenciesCutOff(List<SpanBucket> buckets) {
        return volumes(buckets).values().stream().anyMatch(calls -> calls.size() > MAX_READ_DEPENDENCIES);
    }

    private static List<SpanBucket> busiest(List<SpanBucket> buckets) {
        Map<String, Set<String>> judged = new HashMap<>();
        volumes(buckets)
                .forEach((service, calls) -> judged.put(
                        service,
                        calls.entrySet().stream()
                                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                                        .thenComparing(Map.Entry.comparingByKey()))
                                .limit(MAX_DEPENDENCIES)
                                .map(Map.Entry::getKey)
                                .collect(Collectors.toSet())));
        return buckets.stream()
                .filter(b -> b.dependency().isEmpty() || judged.get(b.service()).contains(b.dependency()))
                .toList();
    }

    /** Calls by service and dependency. */
    private static Map<String, Map<String, Long>> volumes(Collection<SpanBucket> buckets) {
        return buckets.stream()
                .filter(b -> !b.dependency().isEmpty())
                .collect(Collectors.groupingBy(
                        SpanBucket::service,
                        Collectors.groupingBy(SpanBucket::dependency, Collectors.summingLong(SpanBucket::requests))));
    }
}
