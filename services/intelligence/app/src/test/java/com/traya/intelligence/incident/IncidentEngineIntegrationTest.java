package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.intelligence.correlation.RedisWindows;
import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.schema.Topics;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * The full §3.4 slice: sustained anomalies on two related services become ONE
 * open incident with source/victim roles and blast-scaled severity; a single
 * spike stays silent.
 */
@Testcontainers
// close the context (and its background loops) with the containers it points at
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "traya.schema-registry.url=mock://iit",
            "traya.detection.interval-ms=500",
            "traya.detection.rules=classpath:detection-rules-test.yml"
        })
class IncidentEngineIntegrationTest {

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
    IncidentService incidents;

    /** An incident as a restart would leave it: firing rows in Postgres, nothing in memory. */
    private void seedOpenIncident(String incidentId, String seriesKey, double peakZ, long lastFiredAgoMillis) {
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_sweep', 'sweep') ON CONFLICT DO NOTHING");
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                        + " VALUES (?, 'tnt_sweep', 'stranded', 'open', 'high', now(), now())",
                incidentId);
        jdbc.update(
                "INSERT INTO incident_series (incident_id, series_key, peak_z, firing, last_fired_at)"
                        + " VALUES (?, ?, ?, true, ?)",
                incidentId,
                seriesKey,
                peakZ,
                new java.sql.Timestamp(System.currentTimeMillis() - lastFiredAgoMillis));
    }

    private String statusOf(String incidentId) {
        return jdbc.queryForObject("SELECT status FROM incidents WHERE id = ?", String.class, incidentId);
    }

    // the restart case: in-memory detector state is gone, so no recovery ever arrives
    @Test
    void firingSeriesThatGoesSilentIsSweptAndTheIncidentResolves() {
        seedOpenIncident("inc_stale", "tnt_sweep:svc:metric", 6.0, 10 * 60_000);

        incidents.sweepStaleFiringSeries();

        assertThat(statusOf("inc_stale")).isEqualTo("resolved");
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM incident_events WHERE incident_id = 'inc_stale'"
                                + " AND event_type = 'resolve'",
                        Long.class))
                .isEqualTo(1);
    }

    // half a resolve is worse than none: no later sweep looks at a resolved incident again
    @Test
    void anIncidentIsNotResolvedWhenItsTimelineCannotBeWritten() {
        seedOpenIncident("inc_half", "tnt_sweep:svc:half", 6.0, 10 * 60_000);
        jdbc.execute("ALTER TABLE incident_events ADD CONSTRAINT refuse_half"
                + " CHECK (incident_id <> 'inc_half' OR event_type <> 'resolve')");
        try {
            incidents.sweepStaleFiringSeries();

            assertThat(statusOf("inc_half")).isEqualTo("open");
        } finally {
            jdbc.execute("ALTER TABLE incident_events DROP CONSTRAINT refuse_half");
        }

        incidents.sweepStaleFiringSeries();

        assertThat(statusOf("inc_half")).isEqualTo("resolved");
    }

    // a previous sweep settled the series then died before resolving; nothing else revisits it
    @Test
    void anIncidentWhoseSeriesWereAlreadySettledIsStillResolved() {
        seedOpenIncident("inc_stranded", "tnt_sweep:svc:stranded", 6.0, 10 * 60_000);
        jdbc.update("UPDATE incident_series SET firing = false WHERE incident_id = 'inc_stranded'");

        incidents.sweepStaleFiringSeries();

        assertThat(statusOf("inc_stranded")).isEqualTo("resolved");
    }

    @Test
    void aStillFiringSeriesSurvivesTheSweep() {
        seedOpenIncident("inc_live", "tnt_sweep:svc:live", 6.0, 0);

        incidents.sweepStaleFiringSeries();

        assertThat(statusOf("inc_live")).isEqualTo("open");
    }

    @Test
    void aSweptSeriesIsNoLongerHeldByAnIncident() {
        seedOpenIncident("inc_swept", "tnt_sweep:svc:swept", 6.0, 10 * 60_000);
        assertThat(incidents.touchFiring("tnt_sweep", "svc", "never_fired")).isFalse();

        incidents.sweepStaleFiringSeries();

        assertThat(incidents.touchFiring("tnt_sweep", "svc", "swept")).isFalse();
    }

    // there is no button for it, but someone may close an incident in the database: it must not come straight back
    @Test
    void aSeriesWhoseIncidentWasClosedByHandIsStillHeld() {
        seedOpenIncident("inc_closed", "tnt_sweep:svc:closed", 6.0, 0);
        jdbc.update("UPDATE incidents SET status = 'resolved', resolved_at = now() WHERE id = 'inc_closed'");

        assertThat(incidents.touchFiring("tnt_sweep", "svc", "closed")).isTrue();
    }

    // recovery resolves without any in-process bookkeeping, and the peak outlives it
    @Test
    void recoveryResolvesTheIncidentAndKeepsThePeakForSeverity() {
        seedOpenIncident("inc_recover", "tnt_sweep:svc:recovered", 9.0, 0);

        incidents.handleRecovery("tnt_sweep", "svc", "recovered");

        assertThat(statusOf("inc_recover")).isEqualTo("resolved");
        assertThat(jdbc.queryForObject(
                        "SELECT peak_z FROM incident_series WHERE incident_id = 'inc_recover'", Double.class))
                .isEqualTo(9.0);
    }

    /** Baseline plus, optionally, an ongoing spike in the last 90 seconds. */
    private void seedWindow(String service, String metric, double baseline, Double spikeValue) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < 40; i++) {
            long tsMillis = now - 14 * 60_000 + i * 20_000;
            RedisWindows.add(redis, "tnt_iit", service, metric, tsMillis, baseline + (i % 3) * 0.01);
        }
        for (int i = 0; i < 12; i++) {
            long tsMillis = now - 80_000 + i * 7_000;
            double value = spikeValue == null ? baseline : spikeValue;
            RedisWindows.add(redis, "tnt_iit", service, metric, tsMillis, value);
        }
    }

    @Test
    void sustainedCrossServiceAnomaliesCollapseIntoOneCriticalIncident() {
        // topology: checkout calls payment (payment = provider = plausible source)
        graph.observe(new EdgeObservation("tnt_iit", "checkout", "payment", System.currentTimeMillis(), 5, false));

        // one old spike on an unrelated service: must never fire (FOR clause)
        long now = System.currentTimeMillis();
        for (int i = 0; i < 40; i++) {
            RedisWindows.add(redis, "tnt_iit", "web", "process.cpu.utilization", now - 14 * 60_000 + i * 20_000, 0.3);
        }
        RedisWindows.add(redis, "tnt_iit", "web", "process.cpu.utilization", now - 5 * 60_000, 9.0);
        for (int i = 0; i < 10; i++) {
            RedisWindows.add(redis, "tnt_iit", "web", "process.cpu.utilization", now - 60_000 + i * 6_000, 0.3);
        }

        // the incident: both services anomalous, sustained
        seedWindow("payment", "db.pool.pending", 2.0, 40.0);
        seedWindow("checkout", "http.server.duration.p99", 200.0, 2800.0);

        await().atMost(Duration.ofSeconds(45)).untilAsserted(() -> {
            List<Map<String, Object>> incidents =
                    jdbc.queryForList("SELECT id, status, severity FROM incidents WHERE tenant_id = 'tnt_iit'");
            // grouping: exactly one incident despite two anomalous services;
            // status may already have advanced through the #11 analyzer
            assertThat(incidents).hasSize(1);
            assertThat(incidents.get(0).get("status")).isIn("open", "correlating", "analyzed");

            String incidentId = (String) incidents.get(0).get("id");
            List<Map<String, Object>> roles = jdbc.queryForList(
                    "SELECT s.name, isv.role FROM incident_services isv"
                            + " JOIN services s ON s.id = isv.service_id WHERE isv.incident_id = ?",
                    incidentId);
            assertThat(roles).hasSize(2);
            assertThat(roles)
                    .anyMatch(r ->
                            r.get("name").equals("payment") && r.get("role").equals("source"));
            assertThat(roles)
                    .anyMatch(r ->
                            r.get("name").equals("checkout") && r.get("role").equals("victim"));

            // severity reflects blast radius: huge z + two services = critical
            assertThat(incidents.get(0).get("severity")).isEqualTo("critical");
        });

        // stays one incident over further ticks (attach, don't spawn)
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incidents WHERE tenant_id = 'tnt_iit'", Long.class))
                .isEqualTo(1);
        // the single old spike never became an incident
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incident_events WHERE service_name = 'web'", Long.class))
                .isZero();

        // timeline recorded onset before detect, and the opened event went out on kafka
        String incidentId = jdbc.queryForObject("SELECT id FROM incidents WHERE tenant_id = 'tnt_iit'", String.class);
        List<String> types = jdbc.queryForList(
                "SELECT event_type FROM incident_events WHERE incident_id = ? ORDER BY seq", String.class, incidentId);
        assertThat(types.get(0)).isEqualTo("onset");
        assertThat(types).contains("detect", "attach");

        try (var consumer = new KafkaConsumer<String, Object>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG,
                "iit-" + System.nanoTime(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                KafkaAvroDeserializer.class,
                KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://iit",
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG,
                true))) {
            consumer.subscribe(List.of(Topics.INCIDENTS));
            // other incidents share this topic, so look for ours rather than assuming it is first
            List<com.traya.schema.avro.IncidentEvent> seen = new java.util.ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500))
                        .forEach(record -> seen.add((com.traya.schema.avro.IncidentEvent) record.value()));
                assertThat(seen).anySatisfy(event -> {
                    assertThat(event.getKind().name()).isEqualTo("OPENED");
                    assertThat(event.getIncidentId().toString()).isEqualTo(incidentId);
                    assertThat(event.getDetail().toString()).contains("onset_millis");
                });
            });
        }
    }
}
