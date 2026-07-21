package com.traya.apibff;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Raw telemetry query surface over ClickHouse — the explorers behind the
 * conclusion-first views. Every predicate is a bound parameter and every
 * query is prefixed by the tenant from the token, matching the sort key so
 * the scan stays inside one tenant's range.
 */
@RestController
class TelemetryController {

    private static final Logger log = LoggerFactory.getLogger(TelemetryController.class);
    private static final int MAX_LIMIT = 500;
    private static final int DEFAULT_LOOKBACK_MINUTES = 60;
    private static final int TARGET_POINTS = 200;

    private final JdbcTemplate clickhouse;

    TelemetryController(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = clickhouse;
    }

    @GetMapping("/api/v1/logs")
    Map<String, Object> logs(
            Authentication auth,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "100") int limit) {
        String tenant = AuthContext.tenant(auth);
        Window window = Window.of(from, to);
        StringBuilder where = new StringBuilder(
                "WHERE tenant_id = ? AND ts BETWEEN" + " fromUnixTimestamp64Milli(?) AND fromUnixTimestamp64Milli(?)");
        List<Object> args = new ArrayList<>(List.of(tenant, window.fromMillis(), window.toMillis()));
        if (service != null && !service.isBlank()) {
            where.append(" AND service_name = ?");
            args.add(service);
        }
        if (severity != null && !severity.isBlank()) {
            // OTel SeverityText is free-form, so casing varies by SDK
            where.append(" AND upper(severity) = upper(?)");
            args.add(severity);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND positionCaseInsensitive(body, ?) > 0");
            args.add(q);
        }
        args.add(clamp(limit));

        List<Map<String, Object>> data = query(
                        "SELECT service_name, severity, name, body, trace_id,"
                                + " toUnixTimestamp64Milli(ts) AS ts_millis FROM logs " + where
                                + " ORDER BY ts DESC LIMIT ?",
                        args)
                .stream()
                .map(row -> {
                    Map<String, Object> entry = new LinkedHashMap<String, Object>();
                    entry.put("service", row.get("service_name"));
                    entry.put("severity", row.get("severity"));
                    entry.put("name", row.get("name"));
                    entry.put("body", row.get("body"));
                    entry.put("trace_id", blankToNull(row.get("trace_id")));
                    entry.put(
                            "ts",
                            Instant.ofEpochMilli(((Number) row.get("ts_millis")).longValue())
                                    .toString());
                    return entry;
                })
                .toList();
        return Map.of("data", data, "window", window.describe());
    }

    @GetMapping("/api/v1/metrics/names")
    Map<String, Object> metricNames(Authentication auth, @RequestParam(required = false) String service) {
        String tenant = AuthContext.tenant(auth);
        StringBuilder where = new StringBuilder("WHERE tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenant));
        if (service != null && !service.isBlank()) {
            where.append(" AND service_name = ?");
            args.add(service);
        }
        args.add(MAX_LIMIT);
        List<String> names =
                query("SELECT DISTINCT name FROM metrics " + where + " ORDER BY name LIMIT ?", args).stream()
                        .map(row -> String.valueOf(row.get("name")))
                        .toList();
        return Map.of("data", names);
    }

    /**
     * One series per service emitting the metric, bucketed so a wide window
     * returns a readable number of points instead of every raw sample.
     */
    @GetMapping("/api/v1/metrics/series")
    Map<String, Object> metricSeries(
            Authentication auth,
            @RequestParam String name,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        String tenant = AuthContext.tenant(auth);
        Window window = Window.of(from, to);
        long bucketSeconds = window.bucketSeconds();

        StringBuilder where = new StringBuilder("WHERE tenant_id = ? AND name = ? AND ts BETWEEN"
                + " fromUnixTimestamp64Milli(?) AND fromUnixTimestamp64Milli(?)");
        // bucketing by arithmetic keeps the step a bound parameter, not SQL text,
        // and its placeholders lead the SELECT so they bind first
        List<Object> args = new ArrayList<>(
                List.of(bucketSeconds, bucketSeconds, tenant, name, window.fromMillis(), window.toMillis()));
        if (service != null && !service.isBlank()) {
            where.append(" AND service_name = ?");
            args.add(service);
        }

        Map<String, Map<String, Object>> series = new LinkedHashMap<>();
        for (Map<String, Object> row : query(
                "SELECT service_name, intDiv(toUnixTimestamp(ts), ?) * ? AS bucket_sec,"
                        + " avg(value) AS value FROM metrics " + where
                        + " GROUP BY service_name, bucket_sec ORDER BY service_name, bucket_sec",
                args)) {
            String serviceName = String.valueOf(row.get("service_name"));
            Map<String, Object> entry = series.computeIfAbsent(serviceName, key -> {
                Map<String, Object> created = new LinkedHashMap<String, Object>();
                created.put("service", key);
                created.put("name", name);
                created.put("points", new ArrayList<List<Object>>());
                return created;
            });
            @SuppressWarnings("unchecked")
            List<List<Object>> points = (List<List<Object>>) entry.get("points");
            points.add(List.of(((Number) row.get("bucket_sec")).longValue() * 1000L, row.get("value")));
        }
        return Map.of(
                "name", name, "series", series.values(), "window", window.describe(), "bucket_seconds", bucketSeconds);
    }

    /**
     * Trace search. Spans are grouped into traces in ClickHouse rather than in
     * Java: a trace's span count is unbounded, and only the aggregate is shown.
     * Duration is wall-clock across the trace (last span end minus first start),
     * not the root span's own duration, so a missing root still reports sanely.
     */
    @GetMapping("/api/v1/traces")
    Map<String, Object> traces(
            Authentication auth,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String status,
            @RequestParam(name = "min_duration_ms", required = false) Long minDurationMs,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "50") int limit) {
        String tenant = AuthContext.tenant(auth);
        Window window = Window.of(from, to);
        List<Object> args = new ArrayList<>(List.of(tenant, window.fromMillis(), window.toMillis()));
        StringBuilder having = new StringBuilder();
        if (service != null && !service.isBlank()) {
            having.append(" HAVING countIf(service_name = ?) > 0");
            args.add(service);
        }
        if ("error".equalsIgnoreCase(status)) {
            having.append(having.isEmpty() ? " HAVING" : " AND").append(" errors > 0");
        }
        if (minDurationMs != null) {
            having.append(having.isEmpty() ? " HAVING" : " AND").append(" duration_ms >= ?");
            args.add(minDurationMs);
        }
        args.add(clamp(limit));

        List<Map<String, Object>> data = query(
                        "SELECT trace_id, argMin(service_name, ts) AS root_service,"
                                + " argMin(name, ts) AS root_name,"
                                + " min(toUnixTimestamp64Milli(ts)) AS start_millis,"
                                + " max(toUnixTimestamp64Milli(ts) + intDiv(duration_ns, 1000000))"
                                + " - min(toUnixTimestamp64Milli(ts)) AS duration_ms,"
                                + " count() AS spans, uniqExact(service_name) AS services,"
                                + " countIf(status_code = 'ERROR') AS errors"
                                + " FROM spans FINAL WHERE tenant_id = ? AND ts BETWEEN"
                                + " fromUnixTimestamp64Milli(?) AND fromUnixTimestamp64Milli(?)"
                                + " GROUP BY trace_id" + having
                                + " ORDER BY start_millis DESC LIMIT ?",
                        args)
                .stream()
                .map(row -> {
                    Map<String, Object> trace = new LinkedHashMap<String, Object>();
                    trace.put("trace_id", row.get("trace_id"));
                    trace.put("root_service", row.get("root_service"));
                    trace.put("root_name", row.get("root_name"));
                    trace.put(
                            "start",
                            Instant.ofEpochMilli(((Number) row.get("start_millis")).longValue())
                                    .toString());
                    trace.put("duration_ms", ((Number) row.get("duration_ms")).longValue());
                    trace.put("spans", ((Number) row.get("spans")).intValue());
                    trace.put("services", ((Number) row.get("services")).intValue());
                    trace.put("errors", ((Number) row.get("errors")).intValue());
                    return trace;
                })
                .toList();
        return Map.of("data", data, "window", window.describe());
    }

    /** Every span of one trace, ordered for a waterfall render. */
    @GetMapping("/api/v1/traces/{traceId}")
    Map<String, Object> trace(Authentication auth, @PathVariable String traceId) {
        String tenant = AuthContext.tenant(auth);
        List<Map<String, Object>> spans = query(
                        "SELECT service_name, name, span_id, parent_span_id, status_code,"
                                + " toUnixTimestamp64Milli(ts) AS start_millis, duration_ns"
                                + " FROM spans FINAL WHERE tenant_id = ? AND trace_id = ?"
                                + " ORDER BY ts LIMIT ?",
                        List.of(tenant, traceId, MAX_LIMIT))
                .stream()
                .map(row -> {
                    Map<String, Object> span = new LinkedHashMap<String, Object>();
                    span.put("service", row.get("service_name"));
                    span.put("name", row.get("name"));
                    span.put("span_id", row.get("span_id"));
                    span.put("parent_span_id", blankToNull(row.get("parent_span_id")));
                    span.put("status", row.get("status_code"));
                    span.put("start_millis", ((Number) row.get("start_millis")).longValue());
                    span.put("duration_ms", ((Number) row.get("duration_ns")).longValue() / 1_000_000L);
                    return span;
                })
                .toList();
        return Map.of("trace_id", traceId, "spans", spans);
    }

    /**
     * A ClickHouse outage must degrade an explorer to empty, never 500 the
     * page — the control plane and the rest of the dashboard stay usable.
     */
    private List<Map<String, Object>> query(String sql, List<Object> args) {
        try {
            return clickhouse.queryForList(sql, args.toArray());
        } catch (org.springframework.dao.DataAccessException e) {
            log.warn("clickhouse telemetry query unavailable: {}", e.toString());
            return List.of();
        }
    }

    private static int clamp(int limit) {
        return Math.min(Math.max(limit, 1), MAX_LIMIT);
    }

    private static Object blankToNull(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : value;
    }

    /** Explorer time range; defaults to the last hour when unspecified. */
    private record Window(Instant from, Instant to) {

        static Window of(String from, String to) {
            Instant end = to == null || to.isBlank() ? Instant.now() : Instant.parse(to);
            Instant start = from == null || from.isBlank()
                    ? end.minusSeconds(DEFAULT_LOOKBACK_MINUTES * 60L)
                    : Instant.parse(from);
            return new Window(start, end);
        }

        long fromMillis() {
            return from.toEpochMilli();
        }

        long toMillis() {
            return to.toEpochMilli();
        }

        /** Step sized to land near {@value #TARGET_POINTS} points, floored at the 10s write cadence. */
        long bucketSeconds() {
            long span = Math.max(1, to.getEpochSecond() - from.getEpochSecond());
            return Math.max(10, span / TARGET_POINTS);
        }

        Map<String, String> describe() {
            return Map.of("from", from.toString(), "to", to.toString());
        }
    }
}
