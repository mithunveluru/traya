package com.traya.apibff;

import au.com.dius.pact.provider.junit5.HttpTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.junitsupport.loader.PactFolder;
import java.sql.Timestamp;
import java.time.Instant;
import org.apache.hc.core5.http.HttpRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Verifies the consumer-driven pacts the dashboard generated into
 * contracts/pacts. ClickHouse is not needed by these interactions.
 */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "traya.schema-registry.url=mock://pact",
            "traya.intelligence.url=http://localhost:59999",
            "traya.clickhouse.url=jdbc:clickhouse://localhost:59998/none"
        })
@Provider("traya-api-bff")
@PactFolder("../../contracts/pacts")
class PactProviderTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        String sql = java.nio.file.Files.readString(
                java.nio.file.Path.of("../../infrastructure/migrations/postgres/V1__control_plane.sql"));
        try (var connection = java.sql.DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void target(PactVerificationContext context) {
        context.setTarget(new HttpTestTarget("localhost", port));
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider.class)
    void verify(PactVerificationContext context, HttpRequest request) throws Exception {
        // the pact carries a placeholder token; swap in one this provider accepts
        request.removeHeaders("Authorization");
        request.addHeader(
                "Authorization", "Bearer " + TokenMint.mint(TokenMint.DEV_SECRET, "tnt_a", "viewer", 600_000));
        context.verifyInteraction();
    }

    @State("an analyzed incident exists")
    void analyzedIncidentExists() {
        if (jdbc.queryForObject("SELECT count(*) FROM incidents WHERE id = 'inc_a1'", Long.class) > 0) {
            return;
        }
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_a', 'a') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES ('svc_pay', 'tnt_a', 'payment')"
                + " ON CONFLICT DO NOTHING");
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                        + " VALUES ('inc_a1', 'tnt_a', 'db.pool.pending anomaly on payment',"
                        + " 'analyzed', 'critical', ?, now())",
                Timestamp.from(Instant.now().minusSeconds(600)));
        jdbc.update("INSERT INTO incident_services (incident_id, service_id, role)"
                + " VALUES ('inc_a1', 'svc_pay', 'source')");
        jdbc.update("INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail)"
                + " VALUES ('inc_a1', 1, now(), 'onset', 'payment', 'detected change point')");
        jdbc.update("INSERT INTO analysis_results (id, incident_id, engine_version, candidates, confidence)"
                + " VALUES ('ana_1', 'inc_a1', 'rca-1.0.0',"
                + " '{\"topHypothesis\":\"payment pool exhaustion\",\"confidenceLabel\":\"High\"}', 0.92)");
    }
}
