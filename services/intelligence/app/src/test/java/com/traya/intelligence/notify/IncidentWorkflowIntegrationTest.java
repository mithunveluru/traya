package com.traya.intelligence.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.traya.intelligence.incident.IncidentLifecycle;
import com.traya.intelligence.incident.Postmortems;
import com.traya.intelligence.scheduler.SchedulerLease;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
 * The responder half of an incident, end to end: every transition commits its
 * event with its state change, the relay turns those events into exactly one
 * delivery per endpoint, and the postmortem assembles itself from the result.
 *
 * <p>Intervals are pushed out so the relay is driven explicitly; what is under
 * test is what gets recorded, not when a timer fires.
 */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "traya.schema-registry.url=mock://workflow",
            "traya.detection.interval-ms=3600000",
            "traya.incident.sweep-interval-ms=3600000",
            "traya.dependency.snapshot-interval-ms=3600000",
            "traya.outbox.relay-interval-ms=3600000",
            "traya.webhook.send-interval-ms=3600000",
            "traya.dashboard.base-url=https://traya.example.com"
        })
class IncidentWorkflowIntegrationTest {

    private static final String TENANT = "tnt_wf";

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
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    IncidentLifecycle lifecycle;

    @Autowired
    Postmortems postmortems;

    @Autowired
    OutboxRelay relay;

    @Autowired
    SchedulerLease lease;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM webhook_deliveries");
        jdbc.update("DELETE FROM incident_outbox");
        jdbc.update("DELETE FROM suppressions");
        jdbc.update("DELETE FROM webhooks");
        jdbc.update("DELETE FROM incident_annotations");
        jdbc.update("DELETE FROM rca_feedback");
        jdbc.update("DELETE FROM incident_events");
        jdbc.update("DELETE FROM incident_series");
        jdbc.update("DELETE FROM incident_services");
        jdbc.update("DELETE FROM evidence");
        jdbc.update("DELETE FROM analysis_results");
        jdbc.update("DELETE FROM incidents");
        jdbc.update("DELETE FROM service_owners");
        jdbc.update("DELETE FROM events");
        lease.heartbeat();
    }

    private String seedIncident(String tenant, String incidentId) {
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?) ON CONFLICT DO NOTHING", tenant, tenant);
        jdbc.update(
                "INSERT INTO services (id, tenant_id, name) VALUES (?, ?, 'checkout') ON CONFLICT DO NOTHING",
                "svc_" + tenant,
                tenant);
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                        + " VALUES (?, ?, 'checkout latency degradation', 'analyzed', 'high', now(), now())",
                incidentId,
                tenant);
        jdbc.update(
                "INSERT INTO incident_services (incident_id, service_id, role) VALUES (?, ?, 'victim')",
                incidentId,
                "svc_" + tenant);
        return incidentId;
    }

    private String seedWebhook(String url) {
        jdbc.update("INSERT INTO webhooks (id, tenant_id, url, secret) VALUES ('whk_wf', ?, ?, 'shh')", TENANT, url);
        return "whk_wf";
    }

    private List<Map<String, Object>> outbox() {
        return jdbc.queryForList("SELECT kind, detail, published_at, planned_at FROM incident_outbox ORDER BY id");
    }

    private List<Map<String, Object>> deliveries() {
        return jdbc.queryForList("SELECT id, kind, status, payload FROM webhook_deliveries ORDER BY created_at, id");
    }

    @Test
    void acknowledgeRecordsOnceAndRepeatingItChangesNothing() {
        String id = seedIncident(TENANT, "inc_ack");

        assertThat(lifecycle.acknowledge(TENANT, id, "ada")).isTrue();
        assertThat(lifecycle.acknowledge(TENANT, id, "grace")).isFalse();

        Map<String, Object> incident =
                jdbc.queryForMap("SELECT acknowledged_by, acknowledged_at FROM incidents WHERE id = ?", id);
        assertThat(incident.get("acknowledged_by")).isEqualTo("ada");
        assertThat(incident.get("acknowledged_at")).isNotNull();
        assertThat(outbox()).singleElement().extracting(row -> row.get("kind")).isEqualTo("ACKNOWLEDGED");
    }

    @Test
    void resolveThenReopenMovesStatusAndRecordsBothTransitions() {
        String id = seedIncident(TENANT, "inc_cycle");

        assertThat(lifecycle.resolve(TENANT, id, "ada")).isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM incidents WHERE id = ?", String.class, id))
                .isEqualTo("resolved");
        assertThat(lifecycle.resolve(TENANT, id, "ada")).isFalse();

        lifecycle.reopen(TENANT, id, "grace");
        assertThat(jdbc.queryForObject("SELECT status FROM incidents WHERE id = ?", String.class, id))
                .isEqualTo("open");
        assertThat(jdbc.queryForObject("SELECT resolved_at FROM incidents WHERE id = ?", Timestamp.class, id))
                .isNull();

        assertThat(outbox()).extracting(row -> row.get("kind")).containsExactly("RESOLVED", "REOPENED");
    }

    @Test
    void reopeningAnOpenIncidentIsRejected() {
        String id = seedIncident(TENANT, "inc_open");

        assertThatThrownBy(() -> lifecycle.reopen(TENANT, id, "ada"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only a resolved incident");
    }

    @Test
    void annotationsLandOnTheTimelineAndReadBack() {
        String id = seedIncident(TENANT, "inc_note");

        lifecycle.annotate(TENANT, id, "restarted the pool by hand", "ada");

        assertThat(lifecycle.annotations(TENANT, id)).singleElement().satisfies(note -> assertThat(note.get("body"))
                .isEqualTo("restarted the pool by hand"));
        assertThat(jdbc.queryForList(
                        "SELECT detail FROM incident_events WHERE incident_id = ? AND event_type = 'note'",
                        String.class,
                        id))
                .containsExactly("ada: restarted the pool by hand");
    }

    @Test
    void anEmptyAnnotationIsRejected() {
        String id = seedIncident(TENANT, "inc_blank");

        assertThatThrownBy(() -> lifecycle.annotate(TENANT, id, "   ", "ada"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anotherTenantsIncidentIsInvisible() {
        seedIncident("tnt_other", "inc_theirs");

        assertThatThrownBy(() -> lifecycle.acknowledge(TENANT, "inc_theirs", "ada"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> postmortems.render(TENANT, "inc_theirs")).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void theRelayPublishesAndPlansEachEventExactlyOnce() {
        String id = seedIncident(TENANT, "inc_relay");
        seedWebhook("https://example.invalid/hook");
        lifecycle.acknowledge(TENANT, id, "ada");
        lifecycle.resolve(TENANT, id, "ada");

        relay.relay();
        relay.relay();

        assertThat(outbox()).allSatisfy(row -> {
            assertThat(row.get("published_at")).isNotNull();
            assertThat(row.get("planned_at")).isNotNull();
        });
        assertThat(deliveries()).extracting(row -> row.get("kind")).containsExactly("ACKNOWLEDGED", "RESOLVED");
    }

    @Test
    void signalNoiseIsRecordedButNeverNotified() {
        String id = seedIncident(TENANT, "inc_quiet");
        seedWebhook("https://example.invalid/hook");
        lifecycle.assign(TENANT, id, "team-checkout", "ada");
        lifecycle.annotate(TENANT, id, "looking", "ada");

        relay.relay();

        // both were recorded and published, neither paged anyone
        assertThat(outbox()).hasSize(2).allSatisfy(row -> assertThat(row.get("kind"))
                .isEqualTo("UPDATED"));
        assertThat(deliveries()).isEmpty();
        // and neither is evidence, so neither may re-run analysis
        assertThat(outbox())
                .allSatisfy(row -> assertThat(String.valueOf(row.get("detail"))).contains("\"lifecycle\": \"true\""));
    }

    @Test
    void aSuppressionWindowSilencesTheNotificationAndNotTheIncident() {
        String id = seedIncident(TENANT, "inc_maint");
        seedWebhook("https://example.invalid/hook");
        jdbc.update(
                "INSERT INTO suppressions (id, tenant_id, service_name, reason, starts_at, ends_at, created_by)"
                        + " VALUES ('sup_wf', ?, 'checkout', 'db migration', ?, ?, 'ada')",
                TENANT,
                Timestamp.from(Instant.now().minusSeconds(600)),
                Timestamp.from(Instant.now().plusSeconds(600)));

        lifecycle.acknowledge(TENANT, id, "ada");
        relay.relay();

        assertThat(deliveries()).isEmpty();
        // the incident itself is untouched by suppression
        assertThat(jdbc.queryForObject("SELECT acknowledged_by FROM incidents WHERE id = ?", String.class, id))
                .isEqualTo("ada");
        assertThat(outbox()).singleElement().satisfies(row -> assertThat(row.get("planned_at"))
                .isNotNull());
    }

    @Test
    void aSuppressionForAnotherServiceDoesNotApply() {
        String id = seedIncident(TENANT, "inc_elsewhere");
        seedWebhook("https://example.invalid/hook");
        jdbc.update(
                "INSERT INTO suppressions (id, tenant_id, service_name, reason, starts_at, ends_at, created_by)"
                        + " VALUES ('sup_other', ?, 'payments', 'db migration', ?, ?, 'ada')",
                TENANT,
                Timestamp.from(Instant.now().minusSeconds(600)),
                Timestamp.from(Instant.now().plusSeconds(600)));

        lifecycle.acknowledge(TENANT, id, "ada");
        relay.relay();

        assertThat(deliveries()).hasSize(1);
    }

    @Test
    void thePayloadCarriesOwnershipAndADeepLink() throws Exception {
        String id = seedIncident(TENANT, "inc_payload");
        seedWebhook("https://example.invalid/hook");
        jdbc.update(
                "INSERT INTO service_owners (service_id, tenant_id, owner, contact)"
                        + " VALUES (?, ?, 'team-checkout', '#checkout')",
                "svc_" + TENANT,
                TENANT);

        lifecycle.acknowledge(TENANT, id, "ada");
        relay.relay();

        String payload = String.valueOf(deliveries().get(0).get("payload"));
        com.fasterxml.jackson.databind.JsonNode body =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(payload);
        assertThat(body.path("event").asText()).isEqualTo("ACKNOWLEDGED");
        assertThat(body.path("incident").path("url").asText())
                .isEqualTo("https://traya.example.com/incidents/inc_payload");
        com.fasterxml.jackson.databind.JsonNode service =
                body.path("incident").path("affected_services").get(0);
        assertThat(service.path("owner").asText()).isEqualTo("team-checkout");
        assertThat(service.path("contact").asText()).isEqualTo("#checkout");
        assertThat(body.path("detail").path("actor").asText()).isEqualTo("ada");
    }

    @Test
    void thePostmortemAssemblesItselfFromWhatWasRecorded() {
        String id = seedIncident(TENANT, "inc_pm");
        jdbc.update(
                "INSERT INTO service_owners (service_id, tenant_id, owner, contact)"
                        + " VALUES (?, ?, 'team-checkout', '#checkout')",
                "svc_" + TENANT,
                TENANT);
        jdbc.update(
                "INSERT INTO events (id, tenant_id, service_id, event_type, version, occurred_at, idempotency_key)"
                        + " VALUES ('evt_pm', ?, ?, 'deploy', '2.3.1', now() - interval '5 minutes', 'k_pm')",
                TENANT,
                "svc_" + TENANT);
        jdbc.update(
                "INSERT INTO analysis_results (id, incident_id, engine_version, candidates, confidence)"
                        + " VALUES ('ana_pm', ?, 'heuristic-1', ?::jsonb, 0.87)",
                id,
                "{\"topHypothesis\":\"redis EVAL errors\",\"confidenceLabel\":\"High\","
                        + "\"competingHypotheses\":false,\"candidates\":[{\"normalizedScore\":0.87,"
                        + "\"scored\":{\"candidate\":{\"description\":\"637 error spans\",\"service\":\"redis\"}}}]}");
        jdbc.update("INSERT INTO evidence (analysis_id, evidence_type, weight, detail)"
                + " VALUES ('ana_pm', 'negative', 0.9, 'cpu normal on checkout')");
        jdbc.update(
                "INSERT INTO rca_feedback (incident_id, analysis_id, verdict, comment, created_by)"
                        + " VALUES (?, 'ana_pm', 'correct', 'nailed it', 'ada')",
                id);
        lifecycle.annotate(TENANT, id, "rolled back 2.3.1", "ada");
        lifecycle.acknowledge(TENANT, id, "ada");
        lifecycle.resolve(TENANT, id, "grace");

        String markdown = postmortems.render(TENANT, id);

        assertThat(markdown)
                .contains("# Postmortem: checkout latency degradation")
                .contains("| Incident | `inc_pm` |")
                .contains("team-checkout")
                .contains("redis EVAL errors")
                .contains("Confidence: High (0.87)")
                .contains("**Ruled out** — cpu normal on checkout")
                .contains("deploy")
                .contains("2.3.1")
                .contains("rolled back 2.3.1")
                .contains("acknowledged by ada")
                .contains("resolved by grace")
                .contains("`correct` — recorded by ada");
        // duration is computed, not left for a human
        assertThat(markdown).doesNotContain("| Duration | ongoing |");
    }

    @Test
    void aPostmortemForANeverAnalysedIncidentStillRenders() {
        String id = seedIncident(TENANT, "inc_bare");

        assertThat(postmortems.render(TENANT, id))
                .contains("This incident was never analysed.")
                .contains("## Timeline");
    }
}
