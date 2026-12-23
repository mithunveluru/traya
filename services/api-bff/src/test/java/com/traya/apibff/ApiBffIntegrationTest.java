package com.traya.apibff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.schema.Topics;
import com.traya.schema.avro.IncidentEvent;
import com.traya.schema.avro.IncidentEventKind;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** §7 endpoint shapes, tenant isolation, RBAC, and the live WebSocket push. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "traya.schema-registry.url=mock://bff",
            "traya.intelligence.url=http://localhost:59999",
            "traya.auth.secret=" + TokenMint.TEST_SECRET
        })
class ApiBffIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant ONSET = Instant.now().minusSeconds(600);

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @Container
    static final GenericContainer<?> CLICKHOUSE = new GenericContainer<>(
                    DockerImageName.parse("clickhouse/clickhouse-server:24.8"))
            .withEnv("CLICKHOUSE_USER", "traya")
            .withEnv("CLICKHOUSE_PASSWORD", "traya")
            .withEnv("CLICKHOUSE_DB", "traya")
            .withExposedPorts(8123)
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forHttp("/ping")
                    .forPort(8123));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        applyMigrations();
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("traya.clickhouse.url", () -> clickhouseUrl());
        registry.add("traya.clickhouse.username", () -> "traya");
        registry.add("traya.clickhouse.password", () -> "traya");
    }

    static String clickhouseUrl() {
        return "jdbc:clickhouse://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123) + "/traya";
    }

    static void applyMigrations() throws Exception {
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        TestMigrations.applyClickHouse(clickhouseUrl(), "traya", "traya");
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    @Qualifier("clickhouseJdbcTemplate")
    JdbcTemplate clickhouse;

    private static boolean seeded;

    // one shared context across test methods, so seed exactly once
    private void seed() throws Exception {
        synchronized (ApiBffIntegrationTest.class) {
            if (seeded) {
                return;
            }
            seeded = true;
            seedData();
        }
    }

    private void seedData() throws Exception {
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_a', 'a'), ('tnt_b', 'b')");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES"
                + " ('svc_pay', 'tnt_a', 'payment'), ('svc_co', 'tnt_a', 'checkout')");
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                        + " VALUES ('inc_a1', 'tnt_a', 'db.pool.pending anomaly on payment',"
                        + " 'analyzed', 'critical', ?, now())",
                Timestamp.from(ONSET));
        jdbc.update("INSERT INTO incident_services (incident_id, service_id, role) VALUES"
                + " ('inc_a1', 'svc_pay', 'source'), ('inc_a1', 'svc_co', 'victim')");
        jdbc.update("INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail) VALUES"
                + " ('inc_a1', 1, now() - interval '10 minutes', 'onset', 'payment', 'detected change point'),"
                + " ('inc_a1', 2, now() - interval '9 minutes', 'detect', 'payment', 'db.pool.pending z=+7')");
        jdbc.update("INSERT INTO analysis_results (id, incident_id, engine_version, candidates, confidence) VALUES"
                + " ('ana_1', 'inc_a1', 'rca-1.1.0',"
                + " '{\"topHypothesis\":\"payment pool exhaustion\",\"confidenceLabel\":\"High\"}', 0.92)");
        jdbc.update(
                "INSERT INTO events (id, tenant_id, service_id, event_type, version, payload, occurred_at,"
                        + " idempotency_key) VALUES ('evt_a1', 'tnt_a', 'svc_pay', 'deploy', '2.3.1',"
                        + " '{\"commit\":\"abc123\"}'::jsonb, ?, 'deploy:payment:2.3.1')",
                Timestamp.from(ONSET.minusSeconds(120)));
        clickhouse.update(
                "INSERT INTO metrics (tenant_id, service_name, service_version, name, ts, value, attributes,"
                        + " trace_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, "tnt_a");
                    ps.setString(2, "payment");
                    ps.setString(3, "");
                    ps.setString(4, "db.pool.pending");
                    ps.setTimestamp(5, Timestamp.from(ONSET.plusSeconds(60)));
                    ps.setDouble(6, 40.0);
                    ps.setObject(7, Map.of());
                    ps.setString(8, "");
                    ps.setString(9, "idem-bff-1");
                });
        seedLog("tnt_a", "payment", "ERROR", "pool timeout acquiring connection", "trace-aaa", "idem-log-1");
        seedLog("tnt_a", "checkout", "INFO", "order accepted", "", "idem-log-2");
        seedLog("tnt_b", "other", "ERROR", "should never leak across tenants", "", "idem-log-3");
        // one trace, checkout -> payment, the child errors and is the slow hop
        seedSpan("tnt_a", "trace-aaa", "span-root", "", "checkout", "GET /pay", "OK", ONSET, 300, "idem-span-1");
        seedSpan(
                "tnt_a",
                "trace-aaa",
                "span-child",
                "span-root",
                "payment",
                "db.query",
                "ERROR",
                ONSET.plusMillis(50),
                200,
                "idem-span-2");
        seedSpan("tnt_b", "trace-bbb", "span-b", "", "other", "GET /x", "OK", ONSET, 10, "idem-span-3");
    }

    private void seedSpan(
            String tenant,
            String traceId,
            String spanId,
            String parentSpanId,
            String service,
            String name,
            String status,
            Instant start,
            long durationMillis,
            String key) {
        clickhouse.update(
                "INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns,"
                        + " trace_id, span_id, parent_span_id, status_code, attributes, idempotency_key)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, tenant);
                    ps.setString(2, service);
                    ps.setString(3, "");
                    ps.setString(4, name);
                    ps.setTimestamp(5, Timestamp.from(start));
                    ps.setLong(6, durationMillis * 1_000_000L);
                    ps.setString(7, traceId);
                    ps.setString(8, spanId);
                    ps.setString(9, parentSpanId);
                    ps.setString(10, status);
                    ps.setObject(11, Map.of());
                    ps.setString(12, key);
                });
    }

    private void seedLog(String tenant, String service, String severity, String body, String traceId, String key) {
        clickhouse.update(
                "INSERT INTO logs (tenant_id, service_name, service_version, name, severity, ts, body,"
                        + " attributes, trace_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, tenant);
                    ps.setString(2, service);
                    ps.setString(3, "");
                    ps.setString(4, "app");
                    ps.setString(5, severity);
                    ps.setTimestamp(6, Timestamp.from(ONSET));
                    ps.setString(7, body);
                    ps.setObject(8, Map.of());
                    ps.setString(9, traceId);
                    ps.setString(10, key);
                });
    }

    private HttpHeaders headers(String tenant, String role) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, tenant, role, 600_000));
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private JsonNode get(String path, HttpHeaders headers) throws Exception {
        var response =
                rest.exchange(path, org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as("GET %s -> %s", path, response.getStatusCode())
                .isTrue();
        return JSON.readTree(response.getBody());
    }

    @Test
    void incidentEndpointsReturnTheArchitectureShapes() throws Exception {
        seed();
        JsonNode list = get("/api/v1/incidents?status=analyzed&severity=critical", headers("tnt_a", "viewer"));
        JsonNode incident = list.path("data").path(0);
        assertThat(incident.path("id").asText()).isEqualTo("inc_a1");
        assertThat(incident.path("title").asText()).contains("payment");
        assertThat(incident.path("status").asText()).isEqualTo("analyzed");
        assertThat(incident.path("severity").asText()).isEqualTo("critical");
        assertThat(incident.path("onset_at").asText()).isNotBlank();
        assertThat(incident.path("top_hypothesis").asText()).isEqualTo("payment pool exhaustion");
        assertThat(incident.path("confidence").asDouble()).isEqualTo(0.92);
        List<String> roles = List.of(
                incident.path("affected_services").path(0).path("role").asText(),
                incident.path("affected_services").path(1).path("role").asText());
        assertThat(roles).containsExactlyInAnyOrder("source", "victim");
        assertThat(list.path("page").has("has_more")).isTrue();

        JsonNode detail = get("/api/v1/incidents/inc_a1", headers("tnt_a", "viewer"));
        assertThat(detail.path("analysis").path("topHypothesis").asText()).isEqualTo("payment pool exhaustion");
        assertThat(detail.path("engine_version").asText()).isEqualTo("rca-1.1.0");

        JsonNode timeline = get("/api/v1/incidents/inc_a1/timeline", headers("tnt_a", "viewer"));
        JsonNode first = timeline.path("events").path(0);
        assertThat(first.path("seq").asInt()).isEqualTo(1);
        assertThat(first.path("type").asText()).isEqualTo("onset");
        assertThat(first.path("service").asText()).isEqualTo("payment");
        assertThat(first.path("ts").asText()).isNotBlank();

        JsonNode replay = get("/api/v1/incidents/inc_a1/replay", headers("tnt_a", "viewer"));
        assertThat(replay.path("window").path("from").asText()).isNotBlank();
        JsonNode series = replay.path("series").path(0);
        assertThat(series.path("service").asText()).isEqualTo("payment");
        assertThat(series.path("name").asText()).isEqualTo("db.pool.pending");
        assertThat(series.path("points").size()).isGreaterThan(0);
    }

    @Test
    void changesReturnTheChangeLogAndStayTenantScoped() throws Exception {
        seed();
        JsonNode changes = get("/api/v1/changes", headers("tnt_a", "viewer"));
        JsonNode deploy = changes.path("data").path(0);
        assertThat(deploy.path("service").asText()).isEqualTo("payment");
        assertThat(deploy.path("type").asText()).isEqualTo("deploy");
        assertThat(deploy.path("version").asText()).isEqualTo("2.3.1");
        assertThat(deploy.path("occurred_at").asText()).isNotBlank();
        assertThat(deploy.path("payload").path("commit").asText()).isEqualTo("abc123");

        // filterable by service, and never leaks across tenants
        assertThat(get("/api/v1/changes?service=payment", headers("tnt_a", "viewer"))
                        .path("data"))
                .isNotEmpty();
        assertThat(get("/api/v1/changes?service=checkout", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        assertThat(get("/api/v1/changes?type=deploy", headers("tnt_a", "viewer"))
                        .path("data"))
                .isNotEmpty();
        assertThat(get("/api/v1/changes?type=config", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        assertThat(get("/api/v1/changes", headers("tnt_b", "viewer")).path("data"))
                .isEmpty();
    }

    @Test
    void logsAreSearchableFilterableAndTenantScoped() throws Exception {
        seed();
        JsonNode all = get("/api/v1/logs", headers("tnt_a", "viewer")).path("data");
        assertThat(all.size()).isEqualTo(2);

        JsonNode errors =
                get("/api/v1/logs?severity=error", headers("tnt_a", "viewer")).path("data");
        assertThat(errors.size()).isEqualTo(1);
        JsonNode entry = errors.path(0);
        assertThat(entry.path("service").asText()).isEqualTo("payment");
        assertThat(entry.path("body").asText()).contains("pool timeout");
        assertThat(entry.path("trace_id").asText()).isEqualTo("trace-aaa");

        assertThat(get("/api/v1/logs?service=checkout", headers("tnt_a", "viewer"))
                        .path("data")
                        .size())
                .isEqualTo(1);
        assertThat(get("/api/v1/logs?q=POOL+TIMEOUT", headers("tnt_a", "viewer"))
                        .path("data")
                        .size())
                .isEqualTo(1);
        assertThat(get("/api/v1/logs?q=nothing-matches-this", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        // a window that predates the seed excludes everything
        assertThat(get("/api/v1/logs?from=2020-01-01T00:00:00Z&to=2020-01-02T00:00:00Z", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        assertThat(get("/api/v1/logs", headers("tnt_b", "viewer")).path("data").size())
                .isEqualTo(1);
    }

    @Test
    void metricNamesAndSeriesAreBucketedAndTenantScoped() throws Exception {
        seed();
        JsonNode names =
                get("/api/v1/metrics/names", headers("tnt_a", "viewer")).path("data");
        assertThat(names.size()).isEqualTo(1);
        assertThat(names.path(0).asText()).isEqualTo("db.pool.pending");
        assertThat(get("/api/v1/metrics/names", headers("tnt_b", "viewer")).path("data"))
                .isEmpty();

        JsonNode series = get("/api/v1/metrics/series?name=db.pool.pending", headers("tnt_a", "viewer"));
        assertThat(series.path("bucket_seconds").asLong()).isGreaterThanOrEqualTo(10);
        JsonNode first = series.path("series").path(0);
        assertThat(first.path("service").asText()).isEqualTo("payment");
        JsonNode point = first.path("points").path(0);
        // [epochMillis, value] — the bucket is a millisecond timestamp, not seconds
        assertThat(point.path(0).asLong()).isGreaterThan(1_000_000_000_000L);
        assertThat(point.path(1).asDouble()).isEqualTo(40.0);

        assertThat(get("/api/v1/metrics/series?name=db.pool.pending", headers("tnt_b", "viewer"))
                        .path("series"))
                .isEmpty();
    }

    @Test
    void tracesAreGroupedFilterableAndTenantScoped() throws Exception {
        seed();
        JsonNode traces = get("/api/v1/traces", headers("tnt_a", "viewer")).path("data");
        assertThat(traces.size()).isEqualTo(1);
        JsonNode trace = traces.path(0);
        assertThat(trace.path("trace_id").asText()).isEqualTo("trace-aaa");
        // earliest span wins the root, and both spans collapse into one trace row
        assertThat(trace.path("root_service").asText()).isEqualTo("checkout");
        assertThat(trace.path("spans").asInt()).isEqualTo(2);
        assertThat(trace.path("services").asInt()).isEqualTo(2);
        assertThat(trace.path("errors").asInt()).isEqualTo(1);
        // wall clock across the trace: root starts at 0 and runs 300ms
        assertThat(trace.path("duration_ms").asLong()).isEqualTo(300);

        assertThat(get("/api/v1/traces?status=error", headers("tnt_a", "viewer"))
                        .path("data"))
                .isNotEmpty();
        assertThat(get("/api/v1/traces?service=payment", headers("tnt_a", "viewer"))
                        .path("data"))
                .isNotEmpty();
        assertThat(get("/api/v1/traces?service=nonexistent", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        assertThat(get("/api/v1/traces?min_duration_ms=1000", headers("tnt_a", "viewer"))
                        .path("data"))
                .isEmpty();
        assertThat(get("/api/v1/traces", headers("tnt_b", "viewer"))
                        .path("data")
                        .path(0)
                        .path("trace_id")
                        .asText())
                .isEqualTo("trace-bbb");

        JsonNode spans =
                get("/api/v1/traces/trace-aaa", headers("tnt_a", "viewer")).path("spans");
        assertThat(spans.size()).isEqualTo(2);
        assertThat(spans.path(0).path("parent_span_id").isNull()).isTrue();
        assertThat(spans.path(1).path("parent_span_id").asText()).isEqualTo("span-root");
        assertThat(spans.path(1).path("duration_ms").asLong()).isEqualTo(200);
        // a trace belonging to another tenant is not readable by id
        assertThat(get("/api/v1/traces/trace-bbb", headers("tnt_a", "viewer")).path("spans"))
                .isEmpty();
    }

    @Test
    void tenantScopingAndAuthAreEnforced() throws Exception {
        seed();
        // cross-tenant: tenant B sees nothing and cannot read A's incident
        assertThat(get("/api/v1/incidents", headers("tnt_b", "viewer")).path("data"))
                .isEmpty();
        var denied = rest.exchange(
                "/api/v1/incidents/inc_a1",
                org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(headers("tnt_b", "viewer")),
                String.class);
        assertThat(denied.getStatusCode().value()).isEqualTo(404);
        assertThat(denied.getBody()).contains("INCIDENT_NOT_FOUND");

        // no token at all
        assertThat(rest.getForEntity("/api/v1/incidents", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(401);

        // rbac: viewers cannot post feedback
        var forbidden = rest.exchange(
                "/api/v1/incidents/inc_a1/feedback",
                org.springframework.http.HttpMethod.POST,
                new HttpEntity<>("{\"verdict\":\"correct\"}", headers("tnt_a", "viewer")),
                String.class);
        assertThat(forbidden.getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void newIncidentPushesOverWebSocket() throws Exception {
        seed();
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        String token = TokenMint.mint(TokenMint.TEST_SECRET, "tnt_a", "viewer", 600_000);
        WebSocketSession session = new StandardWebSocketClient()
                .execute(
                        new TextWebSocketHandler() {
                            @Override
                            protected void handleTextMessage(WebSocketSession s, TextMessage message) {
                                received.add(message.getPayload());
                            }
                        },
                        new WebSocketHttpHeaders(),
                        java.net.URI.create("ws://localhost:" + port + "/api/v1/stream/incidents?token=" + token))
                .get(10, TimeUnit.SECONDS);
        assertThat(session.isOpen()).isTrue();

        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://bff"))) {
            // produce until the latest-offset feed (which may still be joining) picks one up
            java.util.concurrent.atomic.AtomicReference<String> captured =
                    new java.util.concurrent.atomic.AtomicReference<>();
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                producer.send(new ProducerRecord<>(
                        Topics.INCIDENTS,
                        "tnt_a",
                        IncidentEvent.newBuilder()
                                .setTenantId("tnt_a")
                                .setIncidentId("inc_ws1")
                                .setKind(IncidentEventKind.OPENED)
                                .setOccurredAtEpochMillis(System.currentTimeMillis())
                                .setDetail(Map.of("title", "ws push test"))
                                .build()));
                producer.flush();
                String message = received.poll(2, TimeUnit.SECONDS);
                if (message != null) {
                    captured.set(message);
                }
                return captured.get() != null;
            });
            assertThat(captured.get()).contains("inc_ws1").contains("OPENED");
        }
        session.close();
    }
}
