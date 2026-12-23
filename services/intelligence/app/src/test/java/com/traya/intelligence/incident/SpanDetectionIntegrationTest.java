package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.traya.intelligence.correlation.ClickHouseSpanSeriesSource;
import com.traya.intelligence.correlation.InMemoryDetectorWindows;
import com.traya.intelligence.correlation.SeriesStatsSource.SeriesZ;
import com.traya.intelligence.detection.RuleSet;
import com.traya.security.TestMigrations;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Hand-written spans in a real ClickHouse, through the shipped rules and the detection loop. */
@Testcontainers
class SpanDetectionIntegrationTest {

    private static final long SECOND = 1_000;
    private static final long MINUTE = 60 * SECOND;
    // recent, or the 14-day TTL drops the rows
    private static final long T0 = System.currentTimeMillis() / MINUTE * MINUTE - 60 * MINUTE;
    private static final long FAULT = 30 * MINUTE;
    private static final long END = FAULT + 5 * MINUTE;

    @Container
    static final GenericContainer<?> CLICKHOUSE = new GenericContainer<>(
                    DockerImageName.parse("clickhouse/clickhouse-server:24.8"))
            .withEnv("CLICKHOUSE_USER", "traya")
            .withEnv("CLICKHOUSE_PASSWORD", "traya")
            .withEnv("CLICKHOUSE_DB", "traya")
            .withExposedPorts(8123)
            .waitingFor(Wait.forHttp("/ping").forPort(8123));

    private static JdbcTemplate clickhouse;

    private final InMemoryDetectorWindows windows = new InMemoryDetectorWindows();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<String> rows = new ArrayList<>();
    private final List<String> breaches = new ArrayList<>();
    private String tenant;
    private long now;
    private int spanIds;

    @BeforeAll
    static void migrate() throws Exception {
        String url = "jdbc:clickhouse://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123) + "/traya";
        TestMigrations.applyClickHouse(url, "traya", "traya");
        clickhouse = new JdbcTemplate(new DriverManagerDataSource(url, "traya", "traya"));
    }

    @BeforeEach
    void freshTenant(TestInfo test) {
        clickhouse.execute("SYSTEM START MERGES spans");
        clickhouse.execute("TRUNCATE TABLE spans");
        tenant = test.getTestMethod().orElseThrow().getName();
    }

    private String span(
            String service,
            String parent,
            long atMillis,
            long durationMillis,
            String status,
            Map<String, String> attrs) {
        String id = "s" + spanIds++;
        String map = attrs.entrySet().stream()
                .map(e -> "'" + e.getKey() + "','" + e.getValue() + "'")
                .collect(Collectors.joining(",", "map(", ")"));
        rows.add("('%s','%s','','call',fromUnixTimestamp64Milli(%d),%d,'t','%s','%s','%s',%s,'%s')"
                .formatted(
                        tenant,
                        service,
                        T0 + atMillis,
                        durationMillis * 1_000_000,
                        id,
                        parent,
                        status,
                        attrs.isEmpty() ? "map()" : map,
                        id));
        return id;
    }

    private void store() {
        for (int from = 0; from < rows.size(); from += 2_000) {
            clickhouse.execute("INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns,"
                    + " trace_id, span_id, parent_span_id, status_code, attributes, idempotency_key) VALUES "
                    + String.join(",", rows.subList(from, Math.min(rows.size(), from + 2_000))));
        }
    }

    private static ClickHouseSpanSeriesSource source(JdbcTemplate jdbc) {
        return new ClickHouseSpanSeriesSource(jdbc);
    }

    private List<SeriesZ> stats(long at) {
        return source(clickhouse).seriesStats(tenant, T0 + at - 90 * SECOND, 15 * MINUTE, T0 + at);
    }

    private SeriesZ stat(long at, String service, String metric) {
        return stats(at).stream()
                .filter(s -> s.service().equals(service) && s.metricName().equals(metric))
                .findFirst()
                .orElseThrow();
    }

    private void detect(ClickHouseSpanSeriesSource source, long from, long to) throws Exception {
        IncidentService incidents = mock(IncidentService.class);
        doAnswer(call -> breaches.add(call.getArgument(1) + " " + call.getArgument(2)))
                .when(incidents)
                .handleBreach(any(), any(), any(), anyDouble(), anyLong(), any());
        when(incidents.touchFiring(any(), any(), any())).thenReturn(true);
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(call -> T0 + now);
        String rules;
        try (var yaml = getClass().getResourceAsStream("/detection-rules.yml")) {
            rules = new String(yaml.readAllBytes(), StandardCharsets.UTF_8);
        }
        DetectionLoop loop = new DetectionLoop(
                new WindowCatalog(windows.redis()),
                windows.stats(),
                source,
                RuleSet.parse(rules),
                incidents,
                clock,
                meters,
                5 * MINUTE);
        for (now = from; now <= to; now += 15 * SECOND) {
            loop.tick();
        }
    }

    @Test
    void frozenRedisBehindALimiterIsDetected() throws Exception {
        for (long t = 0; t < END; t += 500) {
            boolean frozen = t >= FAULT;
            boolean rejected = frozen && t % 25_000 != 0;
            String request = span(
                    "limiter",
                    "",
                    t,
                    frozen ? 510 : 12,
                    "UNSET",
                    Map.of("span.kind", "server", "http.response.status_code", rejected ? "429" : "200"));
            span(
                    "limiter",
                    request,
                    t + 1,
                    frozen ? 500 : 2,
                    frozen ? "ERROR" : "UNSET",
                    Map.of("span.kind", "client", "db.system", "redis", "server.address", "10.0.0.7"));
        }
        store();

        detect(source(clickhouse), FAULT - MINUTE, END);

        assertThat(breaches)
                .containsExactlyInAnyOrder(
                        "limiter request.rate_limited_ratio",
                        "limiter request.duration.p95",
                        "limiter dependency.redis.error_ratio",
                        "limiter dependency.redis.duration.p95");
    }

    @Test
    void replayedSpansChangeNothing() {
        // a merge would remove the duplicates before they are read
        clickhouse.execute("SYSTEM STOP MERGES spans");
        for (long t = 0; t < END; t += 500) {
            span("shop", "", t, 10, t % 5_000 == 0 ? "ERROR" : "UNSET", Map.of("span.kind", "server"));
        }
        store();
        List<SeriesZ> once = stats(END);

        store();

        assertThat(clickhouse.queryForObject("SELECT count() FROM spans", Long.class))
                .as("duplicates are really there")
                .isGreaterThan(rows.size());
        assertThat(once).hasSize(4);
        assertThat(stats(END)).containsExactlyInAnyOrderElementsOf(once);
        assertThat(stat(END, "shop", "request.rate").recentMedian()).isEqualTo(2);
    }

    @Test
    void noSpansMeansNoSeries() throws Exception {
        assertThat(source(clickhouse).tenants(T0)).isEmpty();
        assertThat(stats(END)).isEmpty();

        detect(source(clickhouse), FAULT, END);

        assertThat(breaches).isEmpty();
    }

    @Test
    void aFewFailuresAmongFewRequestsAreNotAnIncident() throws Exception {
        for (long t = 0; t < END; t += 2_500) {
            boolean failed = t >= FAULT && t % 15_000 == 0;
            span("shop", "", t, 10, failed ? "ERROR" : "UNSET", Map.of("span.kind", "server"));
        }
        store();

        detect(source(clickhouse), FAULT - MINUTE, END);

        assertThat(stat(END, "shop", "request.error_ratio").recentMedian()).isEqualTo(1 / 6.0);
        assertThat(breaches).isEmpty();
    }

    @Test
    void aFloodOf429FromAnOldAgentIsDetected() throws Exception {
        for (long t = 0; t < END; t += 500) {
            String code = t >= FAULT ? "429" : "200";
            span("shop", "", t, 10, "UNSET", Map.of("span.kind", "server", "http.status_code", code));
        }
        store();

        detect(source(clickhouse), FAULT - MINUTE, END);

        assertThat(breaches).containsExactly("shop request.rate_limited_ratio");
    }

    @Test
    void aFailingDependencyIsDetectedOnItsCaller() throws Exception {
        for (long t = 0; t < END; t += 500) {
            String status = t >= FAULT ? "ERROR" : "UNSET";
            span("shop", "x", t, 5, status, Map.of("span.kind", "client", "peer.service", "payment"));
            span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "client", "server.address", "mail.internal"));
            span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "producer", "messaging.system", "kafka"));
        }
        store();

        detect(source(clickhouse), FAULT - MINUTE, END);

        assertThat(breaches).containsExactly("shop dependency.payment.error_ratio");
        assertThat(stats(END))
                .extracting(SeriesZ::metricName)
                .contains("dependency.mail.internal.rate", "dependency.kafka.rate");
    }

    @Test
    void spansWithoutAKindCountWhereTheyEnterAService() {
        for (long t = 0; t < END; t += 500) {
            String root = span("shop", "", t, 10, "UNSET", Map.of());
            String inner = span("shop", root, t + 1, 8, "UNSET", Map.of());
            String entry = span("payment", inner, t + 2, 5, "UNSET", Map.of());
            span("payment", entry, t + 3, 2, "UNSET", Map.of());
            // a server span whose inner spans carry no kind, as converted zipkin traces look
            String server = span("mixed", "", t, 10, "UNSET", Map.of("span.kind", "server"));
            span("mixed", server, t + 1, 5, "UNSET", Map.of());
        }
        store();

        for (String service : List.of("shop", "payment", "mixed")) {
            assertThat(stat(END, service, "request.rate").recentMedian())
                    .as(service)
                    .isEqualTo(2);
        }
    }

    @Test
    void onlyTheBusiestDependenciesAreKept() {
        for (long t = 0; t < END; t += 5_000) {
            for (int d = 0; d < 25; d++) {
                span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "client", "server.address", "h" + d));
            }
            span("shop", "", t, 5, "UNSET", Map.of("span.kind", "server"));
        }
        for (long t = 0; t < END; t += 5_000) {
            span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "client", "server.address", "h24"));
        }
        Collections.shuffle(rows, new java.util.Random(1));
        store();

        List<String> rates = stats(END).stream()
                .map(SeriesZ::metricName)
                .filter(m -> m.endsWith(".rate"))
                .toList();

        assertThat(rates).hasSize(21).contains("request.rate", "dependency.h24.rate");
    }

    /** Stores what was made since the last call, then asks both a source that has kept buckets and a new one. */
    private void storeAndCompare(ClickHouseSpanSeriesSource kept, long at) {
        store();
        rows.clear();
        assertThat(statsFrom(kept, at)).as("at %d s", at / SECOND).containsExactlyInAnyOrderElementsOf(stats(at));
    }

    private List<SeriesZ> statsFrom(ClickHouseSpanSeriesSource source, long at) {
        return source.seriesStats(tenant, T0 + at - 90 * SECOND, 15 * MINUTE, T0 + at);
    }

    private static double requestRate(List<SeriesZ> stats) {
        return stats.stream()
                .filter(s -> s.metricName().equals("request.rate"))
                .findFirst()
                .orElseThrow()
                .recentMedian();
    }

    private void requests(long from, long to) {
        for (long t = from; t < to; t += 500) {
            span("shop", "", t, 10 + t % 7, t % 5_000 == 0 ? "ERROR" : "UNSET", Map.of("span.kind", "server"));
        }
    }

    @Test
    void keptBucketsGiveTheSameAnswerAsReadingEverything() {
        ClickHouseSpanSeriesSource kept = source(clickhouse);
        for (long tick = 0; tick <= END; tick += 15 * SECOND) {
            // stored once ended, as an exporter sends them
            for (long end = tick - 15 * SECOND; end < tick; end += 1_000) {
                String root = "root" + end;
                span("shop", "", end - 40, 40, "UNSET", Map.of());
                span("payment", root, end - 20, 10 + end % 13, end % 7_000 == 0 ? "ERROR" : "UNSET", Map.of());
                span("payment", "s" + (spanIds - 1), end - 15, 2, "UNSET", Map.of());
                span("mixed", "x", end - 9, 9, "UNSET", Map.of("span.kind", "client", "db.system", "redis"));
                // hung for longer than the buckets that are read again reach back
                span("slow", "", end - 4 * MINUTE, 4 * MINUTE, "ERROR", Map.of("span.kind", "server"));
            }
            storeAndCompare(kept, tick);
        }
        assertThat(statsFrom(kept, END)).extracting(SeriesZ::service).contains("shop", "payment", "mixed", "slow");
    }

    @Test
    void aLateSpanIsCountedAtOnceOrWithTheNextFullRead() {
        ClickHouseSpanSeriesSource kept = source(clickhouse);
        requests(0, FAULT);
        storeAndCompare(kept, FAULT);
        double before = requestRate(statsFrom(kept, FAULT));

        // 75 s old, so twice the usual traffic moves the middle of the recent window
        for (int i = 0; i < 4; i++) {
            requests(FAULT - 75 * SECOND, FAULT - 30 * SECOND);
        }
        storeAndCompare(kept, FAULT);
        assertThat(requestRate(statsFrom(kept, FAULT))).isGreaterThan(before);

        requests(FAULT - 14 * MINUTE, FAULT - 3 * MINUTE);
        store();
        rows.clear();
        long nextFullRead = FAULT + 5 * MINUTE;
        requests(FAULT, nextFullRead);
        store();
        rows.clear();
        long justBefore = nextFullRead - 15 * SECOND;
        assertThat(statsFrom(kept, justBefore)).isNotEqualTo(stats(justBefore));
        storeAndCompare(kept, nextFullRead);
    }

    @Test
    void replayedSpansChangeNothingInKeptBuckets() {
        clickhouse.execute("SYSTEM STOP MERGES spans");
        ClickHouseSpanSeriesSource kept = source(clickhouse);
        requests(0, END);
        store();
        List<SeriesZ> once = statsFrom(kept, END);

        store();

        assertThat(clickhouse.queryForObject("SELECT count() FROM spans", Long.class))
                .as("duplicates are really there")
                .isGreaterThan(rows.size());
        assertThat(once).hasSize(4);
        assertThat(statsFrom(kept, END)).containsExactlyInAnyOrderElementsOf(once);
        assertThat(statsFrom(kept, END + 5 * MINUTE)).containsExactlyInAnyOrderElementsOf(stats(END + 5 * MINUTE));
    }

    @Test
    void aPipelineRunningBehindDoesNotMakeSpansLate() {
        ClickHouseSpanSeriesSource kept = source(clickhouse);
        requests(0, FAULT - 4 * MINUTE);
        storeAndCompare(kept, FAULT);

        requests(FAULT - 4 * MINUTE, FAULT);
        storeAndCompare(kept, FAULT + 15 * SECOND);

        assertThat(requestRate(statsFrom(kept, FAULT + 15 * SECOND))).isEqualTo(2);
    }

    @Test
    void moreDependenciesThanAreReadGiveTheSameAnswer() {
        ClickHouseSpanSeriesSource kept = source(clickhouse);
        for (long t = 0; t < FAULT; t += 15 * SECOND) {
            for (int d = 0; d < 120; d++) {
                span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "client", "server.address", "h" + d));
            }
            span("shop", "x", t, 5, "UNSET", Map.of("span.kind", "client", "server.address", "h119"));
        }
        for (long at = FAULT - MINUTE; at <= FAULT; at += 15 * SECOND) {
            storeAndCompare(kept, at);
        }
    }

    @Test
    void aTenantThatStoppedSendingIsNotRead() {
        AtomicInteger reads = new AtomicInteger();
        ClickHouseSpanSeriesSource source = source(new JdbcTemplate(clickhouse.getDataSource()) {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
                reads.incrementAndGet();
                return super.query(sql, mapper, args);
            }
        });
        requests(0, FAULT);
        store();

        assertThat(source.tenants(T0 + FAULT - 15 * MINUTE)).containsExactly(tenant);
        assertThat(statsFrom(source, FAULT)).isNotEmpty();
        assertThat(reads).hasValue(1);

        long silent = FAULT + 2 * MINUTE;
        assertThat(source.tenants(T0 + silent - 15 * MINUTE)).containsExactly(tenant);
        assertThat(statsFrom(source, silent)).isEmpty();
        assertThat(stats(silent)).isEmpty();
        assertThat(reads).hasValue(1);
    }

    @Test
    void clickHouseDownDoesNotStopMetricDetection() throws Exception {
        for (long t = 0; t < END; t += 15 * SECOND) {
            windows.add("t1", "shop", "http.server.duration.p99", T0 + t, t < FAULT ? 100 + t % 7 : 900);
        }
        var nowhere =
                new JdbcTemplate(new DriverManagerDataSource("jdbc:clickhouse://localhost:1/traya", "traya", "traya"));

        detect(source(nowhere), FAULT - MINUTE, END);

        assertThat(breaches).containsExactly("shop http.server.duration.p99");
        assertThat(meters.counter("traya_detection_span_read_failures_total").count())
                .isPositive();
    }
}
