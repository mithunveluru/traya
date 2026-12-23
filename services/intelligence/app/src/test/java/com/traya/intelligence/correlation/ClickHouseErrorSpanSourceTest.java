package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.ErrorSpanSource.ErrorSpanGroup;
import com.traya.security.TestMigrations;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Which service a failed span counts against, on hand-written spans in a real ClickHouse. */
@Testcontainers
class ClickHouseErrorSpanSourceTest {

    private static final long MINUTE = 60_000;
    // recent, or the 14-day TTL drops the rows
    private static final long ONSET = System.currentTimeMillis() / MINUTE * MINUTE - 10 * MINUTE;
    private static final Map<String, String> CLIENT = Map.of("span.kind", "client");
    private static final Map<String, String> SERVER = Map.of("span.kind", "server");
    private static final Map<String, String> NO_KIND = Map.of();

    @Container
    static final GenericContainer<?> CLICKHOUSE = new GenericContainer<>(
                    DockerImageName.parse("clickhouse/clickhouse-server:24.8"))
            .withEnv("CLICKHOUSE_USER", "traya")
            .withEnv("CLICKHOUSE_PASSWORD", "traya")
            .withEnv("CLICKHOUSE_DB", "traya")
            .withExposedPorts(8123)
            .waitingFor(Wait.forHttp("/ping").forPort(8123));

    private static JdbcTemplate clickhouse;

    private int spans;

    @BeforeAll
    static void migrate() throws Exception {
        String url = "jdbc:clickhouse://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123) + "/traya";
        TestMigrations.applyClickHouse(url, "traya", "traya");
        clickhouse = new JdbcTemplate(new DriverManagerDataSource(url, "traya", "traya"));
    }

    @BeforeEach
    void empty() {
        clickhouse.execute("TRUNCATE TABLE spans");
    }

    private String span(
            String trace,
            String parent,
            String service,
            String name,
            long at,
            String status,
            Map<String, String> attrs) {
        String id = "s" + spans++;
        String map = attrs.entrySet().stream()
                .map(e -> "'" + e.getKey() + "','" + e.getValue() + "'")
                .collect(Collectors.joining(",", "map(", ")"));
        clickhouse.execute("INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns,"
                + " trace_id, span_id, parent_span_id, status_code, attributes, idempotency_key) VALUES"
                + " ('t','%s','','%s',fromUnixTimestamp64Milli(%d),1000000,'%s','%s','%s','%s',%s,'%s')"
                        .formatted(service, name, at, trace, id, parent, status, map, id));
        return id;
    }

    private List<ErrorSpanGroup> read() {
        return new ClickHouseErrorSpanSource(clickhouse)
                .errorSpans(
                        "t",
                        Set.of("web", "checkout", "email", "worker", "db:redis"),
                        ONSET - 15 * MINUTE,
                        ONSET + 2 * MINUTE);
    }

    @Test
    void aFailedCallToAStoreThatSendsNoSpansCountsAgainstTheStore() {
        for (int i = 0; i < 3; i++) {
            String server = span("t" + i, "", "web", "GET /", ONSET + i, "", SERVER);
            span(
                    "t" + i,
                    server,
                    "web",
                    "EVALSHA",
                    ONSET + i,
                    "ERROR",
                    Map.of("span.kind", "client", "db.system", "redis"));
        }

        assertThat(read()).containsExactly(new ErrorSpanGroup("db:redis", "web", "EVALSHA", 3, ONSET));
    }

    @Test
    void aFailedCallCountsAgainstTheServiceThatAnsweredIt() {
        String server = span("t1", "", "checkout", "PlaceOrder", ONSET, "", NO_KIND);
        String call = span("t1", server, "checkout", "SendMail", ONSET, "ERROR", NO_KIND);
        span("t1", call, "email", "SendMail", ONSET, "", NO_KIND);

        assertThat(read()).containsExactly(new ErrorSpanGroup("email", "checkout", "SendMail", 1, ONSET));
    }

    @Test
    void aFailedCallToAServiceThatWentSilentCountsAgainstWhereItUsuallyGoes() {
        String healthy = span("t1", "", "checkout", "PlaceOrder", ONSET - 5 * MINUTE, "", NO_KIND);
        String answered = span("t1", healthy, "checkout", "SendMail", ONSET - 5 * MINUTE, "", NO_KIND);
        span("t1", answered, "email", "SendMail", ONSET - 5 * MINUTE, "", NO_KIND);
        String broken = span("t2", "", "checkout", "PlaceOrder", ONSET, "", NO_KIND);
        span("t2", broken, "checkout", "SendMail", ONSET, "ERROR", NO_KIND);

        assertThat(read()).containsExactly(new ErrorSpanGroup("email", "checkout", "SendMail", 1, ONSET));
    }

    @Test
    void onlyTheDeepestFailureOfARequestCounts() {
        String web = span("t1", "", "web", "GET /", ONSET, "ERROR", SERVER);
        String call = span("t1", web, "web", "PlaceOrder", ONSET, "ERROR", CLIENT);
        String checkout = span("t1", call, "checkout", "PlaceOrder", ONSET, "ERROR", SERVER);
        String mail = span("t1", checkout, "checkout", "SendMail", ONSET, "ERROR", CLIENT);
        span("t1", mail, "email", "SendMail", ONSET, "ERROR", SERVER);

        assertThat(read()).containsExactly(new ErrorSpanGroup("email", "SendMail", 1, ONSET));
    }

    @Test
    void aServiceThatFailsOnItsOwnIsNotExcusedByTheServicesItCalls() {
        String healthy = span("t1", "", "checkout", "PlaceOrder", ONSET - 5 * MINUTE, "", NO_KIND);
        span("t1", healthy, "email", "SendMail", ONSET - 5 * MINUTE, "", NO_KIND);
        span("t2", "", "checkout", "PlaceOrder", ONSET, "ERROR", NO_KIND);
        String server = span("t3", "", "web", "GET /", ONSET, "ERROR", SERVER);
        String call = span("t3", server, "web", "Look", ONSET, "", CLIENT);
        span("t3", call, "email", "Look", ONSET, "", SERVER);

        assertThat(read())
                .containsExactlyInAnyOrder(
                        new ErrorSpanGroup("checkout", "PlaceOrder", 1, ONSET),
                        new ErrorSpanGroup("web", "GET /", 1, ONSET));
    }

    @Test
    void aCallToAnUnknownPlaceIsNamedByItsAddress() {
        String server = span("t1", "", "web", "GET /", ONSET, "", SERVER);
        span(
                "t1",
                server,
                "web",
                "POST",
                ONSET,
                "ERROR",
                Map.of("span.kind", "client", "server.address", "api.bank.test"));

        assertThat(read()).containsExactly(new ErrorSpanGroup("api.bank.test", "web", "POST", 1, ONSET));
    }

    @Test
    void aMessageTheBrokerDidNotTakeCountsAgainstTheBroker() {
        Map<String, String> publish =
                Map.of("span.kind", "producer", "messaging.system", "kafka", "server.address", "kafka-1");
        String healthy = span("t1", "", "web", "POST /", ONSET - 5 * MINUTE, "", SERVER);
        String sent = span("t1", healthy, "web", "orders publish", ONSET - 5 * MINUTE, "", publish);
        span("t1", sent, "worker", "orders process", ONSET - 5 * MINUTE, "", Map.of("span.kind", "consumer"));
        String broken = span("t2", "", "web", "POST /", ONSET, "ERROR", SERVER);
        span("t2", broken, "web", "orders publish", ONSET, "ERROR", publish);

        assertThat(read()).containsExactly(new ErrorSpanGroup("kafka", "web", "orders publish", 1, ONSET));
    }

    @Test
    void aFailureAfterSeveralGoodCallsCountsAgainstTheServiceItself() {
        String server = span("t1", "", "checkout", "PlaceOrder", ONSET, "ERROR", NO_KIND);
        String own = span("t1", server, "checkout", "prepare", ONSET, "ERROR", NO_KIND);
        span("t1", own, "email", "Render", ONSET, "", NO_KIND);
        span("t1", own, "worker", "Quote", ONSET, "", NO_KIND);

        assertThat(read()).containsExactly(new ErrorSpanGroup("checkout", "prepare", 1, ONSET));
    }

    @Test
    void aCallThatWorkedOnRetryDoesNotExcuseTheCaller() {
        String server = span("t1", "", "checkout", "POST /", ONSET, "ERROR", SERVER);
        span(
                "t1",
                server,
                "checkout",
                "GET /quote",
                ONSET + 1,
                "ERROR",
                Map.of("span.kind", "client", "peer.service", "email"));
        String retry = span("t1", server, "checkout", "GET /quote", ONSET + 2, "", CLIENT);
        span("t1", retry, "email", "GET /quote", ONSET + 2, "", SERVER);

        assertThat(read())
                .containsExactlyInAnyOrder(
                        new ErrorSpanGroup("checkout", "POST /", 1, ONSET),
                        new ErrorSpanGroup("email", "checkout", "GET /quote", 1, ONSET + 1));
    }

    @Test
    void aRequestTheCalleeRejectedCountsAgainstTheCaller() {
        for (Map<String, String> refused : List.of(
                Map.of("span.kind", "client", "http.response.status_code", "401"),
                Map.of("span.kind", "client", "rpc.grpc.status_code", "16"))) {
            empty();
            String server = span("t1", "", "checkout", "POST /", ONSET, "", SERVER);
            String call = span("t1", server, "checkout", "GetUser", ONSET, "ERROR", refused);
            span("t1", call, "email", "GetUser", ONSET, "", SERVER);

            assertThat(read()).containsExactly(new ErrorSpanGroup("checkout", "GetUser", 1, ONSET));
        }
    }

    @Test
    void anOverloadedCalleeIsNotExcused() {
        String server = span("t1", "", "checkout", "POST /", ONSET, "", SERVER);
        span(
                "t1",
                server,
                "checkout",
                "Send",
                ONSET,
                "ERROR",
                Map.of("span.kind", "client", "http.response.status_code", "429", "server.address", "mail.test"));

        assertThat(read()).containsExactly(new ErrorSpanGroup("mail.test", "checkout", "Send", 1, ONSET));
    }

    @Test
    void everyFailureIsCountedThoughOnlySomeAreTraced() {
        clickhouse.execute("INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns,"
                + " trace_id, span_id, parent_span_id, status_code, attributes, idempotency_key)"
                + " SELECT 't', 'web', '', 'GET', fromUnixTimestamp64Milli(" + ONSET
                + " + number), 1, toString(number),"
                + " 'a', 'b', 'ERROR', map('span.kind', 'client', 'db.system.name', 'redis'), toString(number)"
                + " FROM numbers(5000)");

        assertThat(read()).containsExactly(new ErrorSpanGroup("db:redis", "web", "GET", 5000, ONSET));
    }
}
