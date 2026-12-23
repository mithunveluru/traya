package com.traya.intelligence.correlation;

import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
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
 * <p>Failed spans are counted per operation, which is a name and where it goes. Of each operation only a sample is
 * traced to its origin, so an outage in which most requests fail costs no more than a small one.
 */
@Component
class ClickHouseErrorSpanSource implements ErrorSpanSource {

    // together they keep a list of span ids below the 256 KiB ClickHouse allows a query
    private static final int SAMPLE = 20;
    private static final int MAX_OPERATIONS = 200;
    /** How far past the window the parents and children of its spans are looked for. */
    private static final long REACH_MILLIS = 5 * 60_000;

    // epoch millis both ways: the jdbc driver mangles Timestamp params and re-interprets UTC wall time
    private static final String IN_WINDOW = " tenant_id = :tenant AND ts BETWEEN fromUnixTimestamp64Milli(:from)"
            + " AND fromUnixTimestamp64Milli(:to)";
    private static final String LIMITS = " SETTINGS max_execution_time = 10, max_threads = 4";

    private static final String SPAN = "cityHash64(trace_id, span_id)";
    private static final String PARENT = "cityHash64(trace_id, parent_span_id)";
    private static final String KIND = "lower(attributes['span.kind'])";
    // databases under the names the dependency graph uses
    private static final String PEER = "multiIf(attributes['peer.service'] != '', attributes['peer.service'],"
            + " attributes['db.system.name'] != '', concat('db:', attributes['db.system.name']),"
            + " attributes['db.system'] != '', concat('db:', attributes['db.system']), '')";
    private static final String ADDRESS = "coalesce(nullIf(attributes['messaging.system'], ''),"
            + " nullIf(attributes['server.address'], ''), attributes['net.peer.name'])";
    private static final String HTTP_STATUS = "toUInt16OrZero(coalesce(nullIf(attributes['http.response.status_code'],"
            + " ''), attributes['http.status_code']))";
    private static final String GRPC_STATUS =
            "coalesce(nullIf(attributes['rpc.response.status_code'], ''), attributes['rpc.grpc.status_code'])";
    /**
     * The callee answered and found fault with the request. Overload (429, RESOURCE_EXHAUSTED) and conflicts it could
     * not settle (ABORTED) are left out: those count against the callee.
     */
    private static final String REJECTED = "(" + HTTP_STATUS + " BETWEEN 400 AND 499 AND " + HTTP_STATUS
            + " NOT IN (408, 425, 429)) OR " + GRPC_STATUS + " IN ('3', '5', '6', '7', '9', '11', '16',"
            + " 'INVALID_ARGUMENT', 'NOT_FOUND', 'ALREADY_EXISTS', 'PERMISSION_DENIED', 'FAILED_PRECONDITION',"
            + " 'OUT_OF_RANGE', 'UNAUTHENTICATED')";
    /** A call its caller cancelled is an error in the span, but no failure of its own. */
    private static final String CANCELLED = "(status_code = 'ERROR' AND " + GRPC_STATUS + " IN ('1', 'CANCELLED'))";

    private static final String FAILED = "(status_code = 'ERROR' AND NOT " + CANCELLED + ")";

    private static final String OPERATION =
            "service_name, name, " + KIND + " AS kind, " + PEER + " AS peer, " + ADDRESS + " AS address";

    private static final String ROUTE = "cityHash64(name, " + ADDRESS + ")";

    private static final String FAILURES =
            "SELECT service_name, name, kind, peer, address, rejected, route, total, first_seen,"
                    + " s.1 AS id, s.2 AS parent, s.3 AS at FROM (SELECT " + OPERATION + ", " + REJECTED
                    + " AS rejected, " + ROUTE + " AS route, count() AS total,"
                    + " toUnixTimestamp64Milli(min(ts)) AS first_seen, groupArraySample(" + SAMPLE + ", 1)((" + SPAN
                    + ", "
                    + PARENT + ", toUnixTimestamp64Milli(ts))) AS sample FROM spans FINAL WHERE" + IN_WINDOW + " AND "
                    + FAILED
                    + " AND service_name IN (:services)"
                    + " GROUP BY service_name, name, kind, peer, address, rejected, route"
                    + " ORDER BY total DESC, service_name, name, address"
                    + " LIMIT " + MAX_OPERATIONS + ") ARRAY JOIN sample AS s" + LIMITS;

    private static final String HEALTHY = "SELECT service_name, route, arrayJoin(sample) AS id FROM ("
            + "SELECT service_name, " + ROUTE + " AS route, groupArraySample(" + SAMPLE
            + ", 1)(" + SPAN + ") AS sample FROM spans WHERE" + IN_WINDOW + " AND status_code != 'ERROR'"
            // hashes, because names can be long enough to exceed the size of a query
            + " AND service_name IN (:services) AND " + ROUTE + " IN (:routes)"
            + " GROUP BY service_name, route)" + LIMITS;

    /** The spans of one name that go to one place. */
    private record Operation(String service, String name, String kind, String peer, String address, boolean rejected) {

        static Operation of(ResultSet rs) throws SQLException {
            return new Operation(
                    rs.getString("service_name"),
                    rs.getString("name"),
                    rs.getString("kind"),
                    rs.getString("peer"),
                    rs.getString("address"),
                    rs.getInt("rejected") == 1);
        }
    }

    private record Failure(
            Operation operation, String route, long total, long firstSeen, String id, String parent, long at) {

        Route usualRoute() {
            return new Route(operation.service(), route);
        }
    }

    /** The calls of a service with one name and address, both in {@code hash}. */
    private record Route(String service, String hash) {}

    /** The spans of one operation directly under a span; {@code failed} unless they worked when tried again. */
    private record Children(Operation operation, boolean failed, boolean cancelled) {}

    private record Parent(String service, String peer) {}

    private record Origin(String service, String caller, String name) {}

    private static final class Tally {
        private double count;
        private long firstSeen = Long.MAX_VALUE;
    }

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
        Map<String, Object> around =
                Map.of("tenant", tenantId, "from", fromMillis - REACH_MILLIS, "to", toMillis + REACH_MILLIS);
        List<Failure> sample = failures(window, services);
        Map<String, List<Children>> children =
                children(around, sample.stream().map(Failure::id).toList());
        Map<String, Parent> parents = parents(around, sample);
        Map<Route, String> usual = usualCallees(window, around, sample);

        Map<Operation, List<Failure>> operations = sample.stream()
                .collect(Collectors.groupingBy(Failure::operation, LinkedHashMap::new, Collectors.toList()));
        Map<Origin, Tally> tallies = new LinkedHashMap<>();
        operations.forEach((operation, failures) -> {
            Map<Origin, List<Failure>> origins = new LinkedHashMap<>();
            for (Failure failure : failures) {
                List<Children> under = children.getOrDefault(failure.id(), List.of());
                origins(failure, under, operations.keySet(), parents, usual)
                        .forEach(o -> origins.computeIfAbsent(o, k -> new ArrayList<>())
                                .add(failure));
            }
            origins.forEach((origin, traced) -> {
                Failure any = traced.get(0);
                Tally tally = tallies.computeIfAbsent(origin, o -> new Tally());
                tally.count += (double) any.total() * traced.size() / failures.size();
                long firstSeen = traced.size() == failures.size()
                        ? any.firstSeen()
                        : traced.stream().mapToLong(Failure::at).min().orElseThrow();
                tally.firstSeen = Math.min(tally.firstSeen, firstSeen);
            });
        });
        return tallies.entrySet().stream()
                .map(e -> new ErrorSpanGroup(
                        e.getKey().service(),
                        e.getKey().caller(),
                        e.getKey().name(),
                        Math.max(1, Math.round(e.getValue().count)),
                        e.getValue().firstSeen))
                .toList();
    }

    /** Where a failure began, empty when that is counted by the failures below it. */
    private static Set<Origin> origins(
            Failure failure,
            List<Children> under,
            Set<Operation> counted,
            Map<String, Parent> parents,
            Map<Route, String> usual) {
        Operation operation = failure.operation();
        List<Operation> failedBelow =
                under.stream().filter(Children::failed).map(Children::operation).toList();
        if (failedBelow.isEmpty()) {
            // nothing else went wrong, so the call was given up because it hung
            failedBelow = under.stream()
                    .filter(Children::cancelled)
                    .map(Children::operation)
                    .toList();
        }
        if (failedBelow.isEmpty()) {
            return Set.of(origin(operation, callee(failure, under, parents, usual), operation.service()));
        }
        // of a service that was not asked for, or past the limit: nothing else would count these
        return failedBelow.stream()
                .filter(child -> !counted.contains(child))
                .map(child -> child.service().equals(operation.service())
                        ? origin(child, named(child), child.service())
                        : origin(child, child.service(), operation.service()))
                .collect(Collectors.toSet());
    }

    private static Origin origin(Operation operation, String callee, String caller) {
        return callee.isEmpty() || callee.equals(caller)
                ? new Origin(caller, "", operation.name())
                : new Origin(callee, caller, operation.name());
    }

    /** What a call says about where it goes. */
    private static String named(Operation call) {
        boolean outgoing = call.kind().equals("client") || call.kind().equals("producer");
        if (call.rejected() || !outgoing && !call.kind().isEmpty()) {
            return "";
        }
        return call.peer().isEmpty() && outgoing ? call.address() : call.peer();
    }

    /** The service a failed call was meant for, empty when the span failed on its own. */
    private static String callee(
            Failure failure, List<Children> under, Map<String, Parent> parents, Map<Route, String> usual) {
        Operation operation = failure.operation();
        // the broker did not take the message; whoever would have read it has no part in that
        if (operation.rejected() || operation.kind().equals("producer")) {
            return named(operation);
        }
        Parent parent = parents.get(failure.parent());
        boolean inside = parent != null && parent.service().equals(operation.service());
        // a span without a kind is a call if it names a peer or was made from inside its own service
        boolean call = operation.kind().equals("client")
                || operation.kind().isEmpty() && (!operation.peer().isEmpty() || inside);
        if (!call) {
            return "";
        }
        if (!under.isEmpty()) {
            String answered = onlyCallee(operation, under);
            if (!answered.isEmpty() || operation.kind().isEmpty()) {
                return answered;
            }
        }
        if (!operation.peer().isEmpty()) {
            return operation.peer();
        }
        // the HTTP request inside the call of a database client
        if (inside && !parent.peer().isEmpty()) {
            return parent.peer();
        }
        String usually = usual.getOrDefault(failure.usualRoute(), "");
        return usually.isEmpty() ? named(operation) : usually;
    }

    /**
     * The one other service directly below, empty when there are several. Below a span without a kind there may be
     * nothing else: one that also has work of its own is not just a call.
     */
    private static String onlyCallee(Operation operation, Collection<Children> under) {
        Set<String> services = under.stream().map(c -> c.operation().service()).collect(Collectors.toSet());
        boolean ownWork = services.remove(operation.service());
        return services.size() != 1 || ownWork && operation.kind().isEmpty()
                ? ""
                : services.iterator().next();
    }

    private List<Failure> failures(Map<String, Object> window, Set<String> services) {
        Map<String, Object> params = new HashMap<>(window);
        params.put("services", services);
        return clickhouse.query(
                FAILURES,
                params,
                (rs, rowNum) -> new Failure(
                        Operation.of(rs),
                        rs.getString("route"),
                        rs.getLong("total"),
                        rs.getLong("first_seen"),
                        rs.getString("id"),
                        rs.getString("parent"),
                        rs.getLong("at")));
    }

    private Map<String, List<Children>> children(Map<String, Object> around, Collection<String> ids) {
        Map<String, List<Children>> children = new HashMap<>();
        if (!ids.isEmpty()) {
            clickhouse.query(
                    "SELECT " + PARENT + " AS parent, " + OPERATION + ", "
                            + "maxIf(" + REJECTED + ", " + FAILED + ") AS rejected, countIf(" + FAILED + ") > 0"
                            // tried again only if it started once the failure was over
                            + " AND maxIf(toUnixTimestamp64Nano(ts), status_code != 'ERROR'"
                            + ") < maxIf(toUnixTimestamp64Nano(ts) + duration_ns, " + FAILED + ") AS failed,"
                            + " countIf(" + CANCELLED + ") > 0 AS cancelled"
                            + " FROM spans WHERE" + IN_WINDOW + " AND " + PARENT + " IN (" + String.join(",", ids) + ")"
                            // reads a message later and on its own account
                            + " AND kind != 'consumer' GROUP BY parent, service_name, name, kind, peer, address"
                            + LIMITS,
                    around,
                    rs -> {
                        children.computeIfAbsent(rs.getString("parent"), p -> new ArrayList<>())
                                .add(new Children(
                                        Operation.of(rs), rs.getInt("failed") == 1, rs.getInt("cancelled") == 1));
                    });
        }
        return children;
    }

    private Map<String, Parent> parents(Map<String, Object> around, List<Failure> sample) {
        Map<String, Parent> parents = new HashMap<>();
        Set<String> ids = sample.stream()
                .filter(f -> f.operation().peer().isEmpty()
                        && (f.operation().kind().equals("client")
                                || f.operation().kind().isEmpty()))
                .map(Failure::parent)
                .collect(Collectors.toSet());
        if (!ids.isEmpty()) {
            clickhouse.query(
                    "SELECT " + SPAN + " AS id, any(service_name) AS service, any(if(" + KIND
                            + " = 'client', " + PEER + ", '')) AS peer FROM spans WHERE" + IN_WINDOW + " AND " + SPAN
                            + " IN ("
                            + String.join(",", ids) + ") GROUP BY id" + LIMITS,
                    around,
                    rs -> {
                        parents.put(rs.getString("id"), new Parent(rs.getString("service"), rs.getString("peer")));
                    });
        }
        return parents;
    }

    /** Where calls of the same name to the same address go when they work, for a callee too broken to send a span. */
    private Map<Route, String> usualCallees(
            Map<String, Object> window, Map<String, Object> around, List<Failure> sample) {
        Map<Route, Operation> wanted = sample.stream()
                .filter(f -> f.operation().peer().isEmpty()
                        && (f.operation().kind().equals("client")
                                || f.operation().kind().isEmpty()))
                .collect(Collectors.toMap(Failure::usualRoute, Failure::operation, (a, b) -> a));
        if (wanted.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = new HashMap<>(window);
        params.put("services", wanted.keySet().stream().map(Route::service).collect(Collectors.toSet()));
        params.put(
                "routes",
                wanted.keySet().stream().map(Route::hash).map(BigInteger::new).collect(Collectors.toSet()));
        Map<Route, List<String>> healthy = new HashMap<>();
        clickhouse.query(HEALTHY, params, rs -> {
            Route route = new Route(rs.getString("service_name"), rs.getString("route"));
            if (wanted.containsKey(route)) {
                healthy.computeIfAbsent(route, r -> new ArrayList<>()).add(rs.getString("id"));
            }
        });
        Map<String, List<Children>> children =
                children(around, healthy.values().stream().flatMap(List::stream).toList());
        Map<Route, String> usual = new HashMap<>();
        healthy.forEach((route, ids) -> usual.put(
                route,
                onlyCallee(
                        wanted.get(route),
                        ids.stream()
                                .flatMap(id -> children.getOrDefault(id, List.of()).stream())
                                .toList())));
        return usual;
    }
}
