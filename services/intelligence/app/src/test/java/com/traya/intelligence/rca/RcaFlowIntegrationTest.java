package com.traya.intelligence.rca;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.intelligence.correlation.Symptom;
import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.schema.avro.IncidentEvent;
import com.traya.schema.avro.IncidentEventKind;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The complete Week-4 loop with no manual trigger: sustained anomaly →
 * incident → automatic correlation + RCA persisted with evidence → feedback.
 * ClickHouse is deliberately absent: analysis must degrade to present
 * evidence (§8), not fail.
 */
@Testcontainers
// close the context (and its background loops) with the containers it points at
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "traya.schema-registry.url=mock://rit",
            "traya.detection.interval-ms=500",
            "traya.detection.rules=classpath:detection-rules-test.yml"
        })
class RcaFlowIntegrationTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("traya.auth.secret", () -> TokenMint.TEST_SECRET);
        applyMigration();
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    static void applyMigration() throws Exception {
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    DependencyGraph graph;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    IncidentAnalyzer analyzer;

    private void seedWindow(String service, String metric, double baseline, double spikeValue) {
        long now = System.currentTimeMillis();
        String key = "win:tnt_rit:" + service + ":" + metric;
        for (int i = 0; i < 40; i++) {
            long tsNanos = (now - 14 * 60_000 + i * 20_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + (baseline + (i % 3) * 0.01));
        }
        for (int i = 0; i < 12; i++) {
            long tsNanos = (now - 80_000 + i * 7_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + spikeValue);
        }
    }

    @Test
    void incidentIsAutomaticallyAnalyzedWithEvidenceAndAcceptsFeedback() throws Exception {
        graph.observe(new EdgeObservation("tnt_rit", "checkout", "payment", System.currentTimeMillis(), 5, false));

        // control plane: the deploy correlation should find (registry rows via SQL)
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_rit', 'rit') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES ('svc_rp', 'tnt_rit', 'payment')"
                + " ON CONFLICT DO NOTHING");
        jdbc.update(
                "INSERT INTO events (id, tenant_id, service_id, event_type, version, occurred_at, idempotency_key)"
                        + " VALUES ('evt_r1', 'tnt_rit', 'svc_rp', 'deploy', 'v9.9', ?, 'dep:rit')"
                        + " ON CONFLICT DO NOTHING",
                new Timestamp(System.currentTimeMillis() - 3 * 60_000));

        // flat cpu on both services: whichever becomes the symptom, cpu-normal
        // must persist as negative evidence
        seedWindow("checkout", "process.cpu.utilization", 0.30, 0.31);
        seedWindow("payment", "process.cpu.utilization", 0.30, 0.31);
        seedWindow("payment", "db.pool.pending", 2.0, 40.0);
        seedWindow("checkout", "http.server.duration.p99", 200.0, 2800.0);

        // the whole loop is autonomous from here
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            List<Map<String, Object>> incidents =
                    jdbc.queryForList("SELECT id, status FROM incidents WHERE tenant_id = 'tnt_rit'");
            assertThat(incidents).hasSize(1);
            assertThat(incidents.get(0).get("status")).isEqualTo("analyzed");
        });

        String incidentId = jdbc.queryForObject("SELECT id FROM incidents WHERE tenant_id = 'tnt_rit'", String.class);
        Map<String, Object> analysis = jdbc.queryForMap(
                "SELECT id, engine_version, confidence, candidates FROM analysis_results"
                        + " WHERE incident_id = ? ORDER BY created_at DESC LIMIT 1",
                incidentId);
        assertThat(analysis.get("engine_version")).isEqualTo("rca-1.1.0");
        assertThat((double) analysis.get("confidence")).isGreaterThan(0);
        assertThat(analysis.get("candidates").toString()).contains("deploy v9.9");

        // evidence DAG rows, negative evidence included
        List<String> evidenceTypes = jdbc.queryForList(
                "SELECT DISTINCT evidence_type FROM evidence WHERE analysis_id = ?", String.class, analysis.get("id"));
        assertThat(evidenceTypes).contains("change", "metric", "negative");

        // timeline gained the analyze entry
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM incident_events WHERE incident_id = ? AND event_type = 'analyze'",
                        Long.class,
                        incidentId))
                .isGreaterThan(0);

        // feedback round-trip into the calibration corpus
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, "tnt_rit", "responder", 600_000));
        var response = rest.postForEntity(
                "/api/v1/incidents/" + incidentId + "/feedback",
                new HttpEntity<>("{\"verdict\":\"correct\",\"comment\":\"spot on\",\"createdBy\":\"it\"}", headers),
                Void.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM rca_feedback WHERE incident_id = ? AND verdict = 'correct'",
                        Long.class,
                        incidentId))
                .isEqualTo(1);

        // guardrails: bad verdict 400, unknown incident 404
        assertThat(rest.postForEntity(
                                "/api/v1/incidents/" + incidentId + "/feedback",
                                new HttpEntity<>("{\"verdict\":\"maybe\"}", headers),
                                String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(400);
        assertThat(rest.postForEntity(
                                "/api/v1/incidents/inc_nope/feedback",
                                new HttpEntity<>("{\"verdict\":\"correct\"}", headers),
                                Void.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(404);

        // another tenant cannot rate this incident, and no token cannot reach it at all
        HttpHeaders foreign = new HttpHeaders();
        foreign.setContentType(MediaType.APPLICATION_JSON);
        foreign.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, "tnt_other", "responder", 600_000));
        assertThat(rest.postForEntity(
                                "/api/v1/incidents/" + incidentId + "/feedback",
                                new HttpEntity<>("{\"verdict\":\"correct\"}", foreign),
                                Void.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(404);
        assertThat(rest.postForEntity(
                                "/api/v1/incidents/" + incidentId + "/feedback",
                                new HttpEntity<>("{\"verdict\":\"correct\"}", new HttpHeaders()),
                                Void.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(401);
    }

    /**
     * Detection is a race: a failing provider's own metric can breach before the
     * user-facing symptom it causes. Analysing from that provider asks "what
     * broke the leaf?" — a question with no downstream answer — so the incident
     * must be analysed from its victim regardless of which series fired first.
     */
    @Test
    void incidentIsAnalyzedFromItsVictimEvenWhenTheProviderBreachedFirst() {
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_vic', 'vic') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES ('svc_api', 'tnt_vic', 'api'),"
                + " ('svc_leaf', 'tnt_vic', 'leafdb') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                + " VALUES ('inc_vic', 'tnt_vic', 'leafdb.query.duration anomaly on leafdb', 'open', 'high',"
                + " now() - interval '4 minutes', now() - interval '4 minutes')");
        // the provider won the race and opened the incident; the victim attached after
        jdbc.update("INSERT INTO incident_services (incident_id, service_id, role) VALUES"
                + " ('inc_vic', 'svc_leaf', 'source'), ('inc_vic', 'svc_api', 'victim')");
        jdbc.update("INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail) VALUES"
                + " ('inc_vic', 1, now() - interval '4 minutes', 'detect', 'leafdb',"
                + "  'leafdb.query.duration z=9.1 (latency)'),"
                + " ('inc_vic', 2, now() - interval '3 minutes', 'attach', 'api',"
                + "  'http.server.duration.p99 z=7.4 (latency)')");

        IncidentEvent event = IncidentEvent.newBuilder()
                .setTenantId("tnt_vic")
                .setIncidentId("inc_vic")
                .setKind(IncidentEventKind.UPDATED)
                .setOccurredAtEpochMillis(System.currentTimeMillis())
                .build();

        assertThat(analyzer.symptomFor(event))
                .isNotNull()
                .extracting(Symptom::service, Symptom::signalName)
                .containsExactly("api", "http.server.duration.p99");
    }
}
