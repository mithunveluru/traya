package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import java.sql.Timestamp;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** The real adapters (Postgres changes, Redis windows, ClickHouse spans) feeding the engine. */
@Testcontainers
// close the context (and its background loops) with the containers it points at
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CorrelationEngineIntegrationTest {

    private static final long ONSET = System.currentTimeMillis();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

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
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("traya.clickhouse.url", () -> clickhouseUrl());
        registry.add("traya.clickhouse.username", () -> "traya");
        registry.add("traya.clickhouse.password", () -> "traya");
    }

    static String clickhouseUrl() {
        return "jdbc:clickhouse://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123) + "/traya";
    }

    static void applyMigrations() throws Exception {
        String postgresSql = java.nio.file.Files.readString(
                java.nio.file.Path.of("../../../infrastructure/migrations/postgres/V1__control_plane.sql"));
        try (var connection = java.sql.DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute(postgresSql);
        }
        String clickhouseSql = java.nio.file.Files.readString(
                java.nio.file.Path.of("../../../infrastructure/migrations/clickhouse/001_telemetry.sql"));
        try (var connection = java.sql.DriverManager.getConnection(clickhouseUrl(), "traya", "traya");
                var statement = connection.createStatement()) {
            for (String stmt : clickhouseSql.split(";")) {
                if (!stmt.isBlank()) {
                    statement.execute(stmt);
                }
            }
        }
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("clickhouseJdbcTemplate")
    JdbcTemplate clickhouse;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    DependencyGraph graph;

    @Autowired
    CorrelationEngine engine;

    private void seedWindow(String service, String metric, double baselineValue, double windowValue) {
        String key = "win:tnt_it:" + service + ":" + metric;
        for (int i = 0; i < 30; i++) {
            long tsNanos = (ONSET - 10 * 60_000 + i * 10_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + (baselineValue + (i % 3) * 0.01));
        }
        for (int i = 0; i < 5; i++) {
            long tsNanos = (ONSET + 10_000 + i * 10_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + windowValue);
        }
    }

    @Test
    void realStoresFeedTheCheckoutPaymentScenario() {
        // control plane: tenant, service, and a deploy 2 minutes before onset
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_it', 'it') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES ('svc_pay', 'tnt_it', 'payment')"
                + " ON CONFLICT DO NOTHING");
        jdbc.update(
                "INSERT INTO events (id, tenant_id, service_id, event_type, version, occurred_at, idempotency_key)"
                        + " VALUES ('evt_1', 'tnt_it', 'svc_pay', 'deploy', 'v2.3.1', ?, 'dep:pay:v2.3.1')"
                        + " ON CONFLICT DO NOTHING",
                new Timestamp(ONSET - 2 * 60_000));

        // topology: checkout → payment
        graph.observe(new EdgeObservation("tnt_it", "checkout", "payment", ONSET, 5, false));

        // hot windows: payment pool anomalous, checkout cpu flat
        seedWindow("payment", "db.pool.pending", 2.0, 40.0);
        seedWindow("checkout", "process.cpu.utilization", 0.30, 0.31);

        // telemetry: error spans on the payment→db hop
        clickhouse.update(
                "INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns, trace_id,"
                        + " span_id, parent_span_id, status_code, attributes, idempotency_key)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, "tnt_it");
                    ps.setString(2, "payment");
                    ps.setString(3, "");
                    ps.setString(4, "db.query");
                    ps.setTimestamp(5, new Timestamp(ONSET - 60_000));
                    ps.setLong(6, 5_000_000L);
                    ps.setString(7, "tr1");
                    ps.setString(8, "sp1");
                    ps.setString(9, "");
                    ps.setString(10, "ERROR");
                    ps.setObject(11, java.util.Map.of("k", "v"));
                    ps.setString(12, "idem1");
                });

        CorrelationResult result =
                engine.correlate(new Symptom("tnt_it", "checkout", "http.server.duration.p99", ONSET));

        assertThat(result.candidates()).hasSize(3);
        assertThat(result.candidates().get(0).candidate().service()).isEqualTo("payment");
        assertThat(result.candidates())
                .anyMatch(c -> c.candidate().description().contains("deploy v2.3.1"))
                .anyMatch(c -> c.candidate().description().contains("db.pool.pending")
                        && c.candidate().strengthZ() > 3)
                .anyMatch(c -> c.candidate().description().contains("db.query"));
        assertThat(result.negativeEvidence()).anyMatch(e -> e.description().contains("process.cpu.utilization normal"));
    }
}
