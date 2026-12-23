package com.traya.intelligence.correlation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Failed spans in the blast window, counted where the failure began: a span whose own child failed is only passing it
 * on, and a failed call counts against the service that was called.
 *
 * <p>Every failed span is counted, but only a sample of each name is traced to its origin, so an outage in which most
 * requests fail costs no more than a small one.
 */
@Component
class ClickHouseErrorSpanSource implements ErrorSpanSource {

    private static final int SAMPLE = 50;
    private static final int MAX_NAMES = 40;

    // epoch millis both ways: the jdbc driver mangles Timestamp params and re-interprets UTC wall time
    private static final String IN_WINDOW = " tenant_id = :tenant AND ts BETWEEN fromUnixTimestamp64Milli(:from)"
            + " AND fromUnixTimestamp64Milli(:to)";
    private static final String LIMITS = " SETTINGS max_execution_time = 10, max_threads = 4";

    private static final String SPAN = "cityHash64(trace_id, span_id)";
    private static final String PARENT = "cityHash64(trace_id, parent_span_id)";
    private static final String HTTP_STATUS = "toUInt16OrZero(coalesce(nullIf(attributes['http.response.status_code'],"
            + " ''), attributes['http.status_code']))";

    private static final String FAILED = "SELECT service_name, name, total, first_seen, s.1 AS id, s.2 AS parent,"
            + " s.3 AS kind, s.4 AS peer, s.5 AS address, s.6 AS rejected, s.7 AS at FROM ("
            + "SELECT service_name, name, count() AS total, toUnixTimestamp64Milli(min(ts)) AS first_seen,"
            + " groupArraySample(" + SAMPLE + ", 1)((" + SPAN + ", " + PARENT + ", lower(attributes['span.kind']),"
            // the names the dependency graph uses
            + " multiIf(attributes['peer.service'] != '', attributes['peer.service'],"
            + " attributes['db.system.name'] != '', concat('db:', attributes['db.system.name']),"
            + " attributes['db.system'] != '', concat('db:', attributes['db.system']), ''),"
            + " coalesce(nullIf(attributes['messaging.system'], ''), nullIf(attributes['server.address'], ''),"
            + " attributes['net.peer.name']),"
            // the callee answered and found fault with the request; the gRPC codes are those a server does not count
            // as its own error
            + " (" + HTTP_STATUS + " BETWEEN 400 AND 499 AND " + HTTP_STATUS + " NOT IN (408, 425, 429))"
            + " OR attributes['rpc.grpc.status_code'] IN ('3', '5', '6', '7', '9', '11', '16'),"
            + " toUnixTimestamp64Milli(ts))) AS sample"
            + " FROM spans FINAL WHERE" + IN_WINDOW + " AND status_code = 'ERROR' AND service_name IN (:services)"
            + " GROUP BY service_name, name ORDER BY total DESC, service_name, name LIMIT " + MAX_NAMES
            + ") ARRAY JOIN sample AS s" + LIMITS;

    private static final String HEALTHY = "SELECT service_name, name, arrayJoin(groupArraySample(" + SAMPLE + ", 1)("
            + SPAN + ")) AS id FROM spans WHERE" + IN_WINDOW + " AND status_code != 'ERROR'"
            + " AND service_name IN (:services) AND name IN (:names) GROUP BY service_name, name" + LIMITS;

    private record Failed(
            String service,
            String name,
            long total,
            long firstSeen,
            String id,
            String parent,
            String kind,
            String peer,
            String address,
            boolean rejected,
            long at) {

        boolean isCall(Map<String, String> parents) {
            // a span without a kind is a call if it names a peer or was made from inside its own service
            return kind.equals("client") || kind.isEmpty() && (!peer.isEmpty() || service.equals(parents.get(parent)));
        }

        Operation operation() {
            return new Operation(service, name);
        }
    }

    private record Operation(String service, String name) {}

    /** The spans of one name directly under a span; {@code failed} if the last of them did. */
    private record Children(String service, boolean failed) {}

    private record Origin(String service, String caller) {}

    private final NamedParameterJdbcTemplate clickhouse;

    ClickHouseErrorSpanSource(@Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse) {
        this.clickhouse = new NamedParameterJdbcTemplate(clickhouse);
    }

    @Override
    public List<ErrorSpanGroup> errorSpans(String tenantId, Set<String> services, long fromMillis, long toMillis) {
        if (services.isEmpty()) {
            return List.of();
        }
        Map<String, Object> window = Map.of("tenant", tenantId, "from", fromMillis, "to", toMillis);
        List<Failed> sample = failed(window, services);
        Map<String, List<Children>> children =
                children(window, sample.stream().map(Failed::id).toList());
        Map<String, String> parents = parents(window, sample);
        Map<Operation, String> usual = usualCallees(window, sample);

        Map<Operation, Map<Origin, List<Failed>>> origins = new LinkedHashMap<>();
        for (Failed span : sample) {
            Map<Origin, List<Failed>> found = origins.computeIfAbsent(span.operation(), o -> new LinkedHashMap<>());
            List<Children> under = children.getOrDefault(span.id(), List.of());
            // a failed child that was retried with success does not explain why its parent failed
            if (under.stream().noneMatch(Children::failed)) {
                String callee = callee(span, under, parents, usual);
                Origin origin = callee.isEmpty() || callee.equals(span.service())
                        ? new Origin(span.service(), "")
                        : new Origin(callee, span.service());
                found.computeIfAbsent(origin, o -> new ArrayList<>()).add(span);
            }
        }

        Map<Operation, Long> sampled =
                sample.stream().collect(Collectors.groupingBy(Failed::operation, Collectors.counting()));
        List<ErrorSpanGroup> groups = new ArrayList<>();
        origins.forEach((operation, found) -> found.forEach((origin, spans) -> {
            Failed any = spans.get(0);
            boolean all = spans.size() == sampled.get(operation);
            groups.add(new ErrorSpanGroup(
                    origin.service(),
                    origin.caller(),
                    operation.name(),
                    Math.round((double) any.total() * spans.size() / sampled.get(operation)),
                    all
                            ? any.firstSeen()
                            : spans.stream().mapToLong(Failed::at).min().orElseThrow()));
        }));
        return groups;
    }

    /** The service a failed call was meant for, empty when the span failed on its own. */
    private static String callee(
            Failed span, List<Children> under, Map<String, String> parents, Map<Operation, String> usual) {
        if (span.rejected()) {
            return "";
        }
        if (span.kind().equals("producer")) {
            // the broker did not take the message; whoever would have read it has no part in that
            return span.peer().isEmpty() ? span.address() : span.peer();
        }
        if (!span.isCall(parents)) {
            return "";
        }
        if (!under.isEmpty()) {
            String answered = onlyCallee(span, under);
            if (!answered.isEmpty() || span.kind().isEmpty()) {
                return answered;
            }
        }
        if (!span.peer().isEmpty()) {
            return span.peer();
        }
        String usually = usual.getOrDefault(span.operation(), "");
        return usually.isEmpty() && span.kind().equals("client") ? span.address() : usually;
    }

    /**
     * The one other service directly below, empty when there are several. Below a span without a kind there may be
     * nothing else: one that also has work of its own is not just a call.
     */
    private static String onlyCallee(Failed span, Collection<Children> under) {
        Set<String> services = under.stream().map(Children::service).collect(Collectors.toCollection(HashSet::new));
        boolean ownWork = services.remove(span.service());
        return services.size() != 1 || ownWork && span.kind().isEmpty()
                ? ""
                : services.iterator().next();
    }

    private List<Failed> failed(Map<String, Object> window, Set<String> services) {
        Map<String, Object> params = new HashMap<>(window);
        params.put("services", services);
        return clickhouse.query(
                FAILED,
                params,
                (rs, rowNum) -> new Failed(
                        rs.getString("service_name"),
                        rs.getString("name"),
                        rs.getLong("total"),
                        rs.getLong("first_seen"),
                        rs.getString("id"),
                        rs.getString("parent"),
                        rs.getString("kind"),
                        rs.getString("peer"),
                        rs.getString("address"),
                        rs.getInt("rejected") == 1,
                        rs.getLong("at")));
    }

    private Map<String, List<Children>> children(Map<String, Object> window, Collection<String> ids) {
        Map<String, List<Children>> children = new HashMap<>();
        if (!ids.isEmpty()) {
            clickhouse.query(
                    "SELECT " + PARENT + " AS parent, service_name, name,"
                            + " argMax(status_code, ts) = 'ERROR' AS failed FROM spans WHERE" + IN_WINDOW + " AND "
                            + PARENT + " IN (" + String.join(",", ids) + ")"
                            // reads a message later and on its own account
                            + " AND lower(attributes['span.kind']) != 'consumer'"
                            + " GROUP BY parent, service_name, name" + LIMITS,
                    window,
                    rs -> {
                        children.computeIfAbsent(rs.getString("parent"), p -> new ArrayList<>())
                                .add(new Children(rs.getString("service_name"), rs.getInt("failed") == 1));
                    });
        }
        return children;
    }

    /** The service of each parent, only looked up for spans that do not say what kind they are. */
    private Map<String, String> parents(Map<String, Object> window, List<Failed> sample) {
        Map<String, String> parents = new HashMap<>();
        Set<String> ids = sample.stream()
                .filter(span -> span.kind().isEmpty())
                .map(Failed::parent)
                .collect(Collectors.toSet());
        if (!ids.isEmpty()) {
            clickhouse.query(
                    "SELECT " + SPAN + " AS id, any(service_name) AS service FROM spans WHERE" + IN_WINDOW + " AND "
                            + SPAN + " IN (" + String.join(",", ids) + ") GROUP BY id" + LIMITS,
                    window,
                    rs -> {
                        parents.put(rs.getString("id"), rs.getString("service"));
                    });
        }
        return parents;
    }

    /** Where calls of the same name go when they work, for a callee too broken to send a span. */
    private Map<Operation, String> usualCallees(Map<String, Object> window, List<Failed> sample) {
        Map<Operation, Failed> wanted = sample.stream()
                .filter(span -> span.peer().isEmpty()
                        && (span.kind().equals("client") || span.kind().isEmpty()))
                .collect(Collectors.toMap(Failed::operation, span -> span, (a, b) -> a));
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = new HashMap<>(window);
        params.put("services", wanted.keySet().stream().map(Operation::service).collect(Collectors.toSet()));
        params.put("names", wanted.keySet().stream().map(Operation::name).collect(Collectors.toSet()));
        Map<Operation, List<String>> healthy = new HashMap<>();
        clickhouse.query(HEALTHY, params, rs -> {
            Operation operation = new Operation(rs.getString("service_name"), rs.getString("name"));
            if (wanted.containsKey(operation)) {
                healthy.computeIfAbsent(operation, o -> new ArrayList<>()).add(rs.getString("id"));
            }
        });
        Map<String, List<Children>> children =
                children(window, healthy.values().stream().flatMap(List::stream).toList());
        Map<Operation, String> usual = new HashMap<>();
        healthy.forEach((operation, ids) -> usual.put(
                operation,
                onlyCallee(
                        wanted.get(operation),
                        ids.stream()
                                .flatMap(id -> children.getOrDefault(id, List.of()).stream())
                                .toList())));
        return usual;
    }
}
