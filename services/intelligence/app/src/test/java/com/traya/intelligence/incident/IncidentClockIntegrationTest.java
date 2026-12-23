package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.dependency.EdgeObservation;
import com.traya.schema.Topics;
import com.traya.schema.avro.ChangeEvent;
import com.traya.schema.avro.ChangeType;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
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

/** With the clock set to 2001, nothing an incident writes may carry today's date. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "traya.schema-registry.url=mock://ict",
            "traya.detection.rules=classpath:detection-rules-test.yml",
            "traya.detection.interval-ms=3600000",
            "traya.incident.sweep-interval-ms=3600000",
            "traya.dependency.snapshot-interval-ms=500"
        })
class IncidentClockIntegrationTest {

    private static final Instant START = Instant.parse("2001-02-03T04:05:06Z");

    static final class SettableClock extends Clock {
        volatile Instant now = START;

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @TestConfiguration
    static class TestClock {
        @Bean
        @Primary
        SettableClock settableClock() {
            return new SettableClock();
        }
    }

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        registry.add("traya.auth.secret", () -> TokenMint.TEST_SECRET);
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    SettableClock clock;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DependencyGraph graph;

    @Autowired
    IncidentService incidents;

    @Autowired
    DetectionLoop detection;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    TestRestTemplate rest;

    @BeforeEach
    void resetClock() {
        clock.now = START;
    }

    @Test
    void detectionReadsItsWindowAndOnsetFromTheInjectedClock() {
        String key = "win:tnt_loop:payment:http.server.duration.p99";
        for (int i = 0; i < 40; i++) {
            seedSample(key, START.minusSeconds(14 * 60 - i * 15), 200 + (i % 3) * 0.01);
        }
        for (int i = 0; i < 12; i++) {
            seedSample(key, START.minusSeconds(80 - i * 7), 2800);
        }

        detection.tick();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incidents WHERE tenant_id = 'tnt_loop'", Long.class))
                .isZero();
        // the test rule fires after two seconds
        clock.now = START.plusSeconds(3);
        detection.tick();

        List<String> opened = jdbc.queryForList("SELECT id FROM incidents WHERE tenant_id = 'tnt_loop'", String.class);
        assertThat(opened).hasSize(1);
        assertThat(incidentTime(opened.get(0), "onset_at")).isEqualTo(START);
        assertThat(incidentTime(opened.get(0), "detected_at")).isEqualTo(START.plusSeconds(3));
    }

    private void seedSample(String key, Instant at, double value) {
        redis.opsForList().leftPush(key, at.toEpochMilli() * 1_000_000L + ":" + value);
    }

    @Test
    void everyStoredTimeFollowsTheInjectedClock() throws Exception {
        Instant onset = START.minusSeconds(60);
        // stored first, so the analysis has a change to cite as evidence
        produceChange(onset.minusSeconds(60));
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Long.class))
                        .isEqualTo(1));
        incidents.handleBreach("tnt_ict", "checkout", "latency", 6.0, onset.toEpochMilli(), "test");

        String id = jdbc.queryForObject("SELECT id FROM incidents WHERE tenant_id = 'tnt_ict'", String.class);
        assertThat(incidentTime(id, "onset_at")).isEqualTo(onset);
        assertThat(incidentTime(id, "detected_at")).isEqualTo(START);
        assertThat(lastFiredAt(id)).isEqualTo(START);
        // the background analysis writes through the same clock
        await().atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(status(id)).isEqualTo("analyzed"));
        assertThat(jdbc.queryForObject(
                                "SELECT created_at FROM analysis_results WHERE incident_id = ?", Timestamp.class, id)
                        .toInstant())
                .isEqualTo(START);
        sendFeedback(id);

        Instant touched = START.plus(Duration.ofMinutes(4));
        clock.now = touched;
        incidents.touchFiring("tnt_ict", "checkout", "latency");
        assertThat(lastFiredAt(id)).isEqualTo(touched);

        clock.now = touched.plus(Duration.ofMinutes(4));
        incidents.sweepStaleFiringSeries();
        assertThat(status(id)).isEqualTo("analyzed");

        Instant resolved = touched.plus(Duration.ofMinutes(6));
        clock.now = resolved;
        incidents.sweepStaleFiringSeries();
        assertThat(status(id)).isEqualTo("resolved");
        assertThat(incidentTime(id, "resolved_at")).isEqualTo(resolved);
        assertThat(incidentTime(id, "updated_at")).isEqualTo(resolved);

        // edges seen just now on this clock are decades stale on the real one
        graph.observe(new EdgeObservation("tnt_ict", "checkout", "payment", resolved.toEpochMilli(), 5, false));
        await().atMost(Duration.ofSeconds(20)).during(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(
                        jdbc.queryForObject("SELECT count(*) FROM service_edges", Long.class))
                .isEqualTo(1));

        assertNoColumnHoldsRealTime();
    }

    private void produceChange(Instant occurredAt) {
        var event = ChangeEvent.newBuilder()
                .setTenantId("tnt_ict")
                .setServiceName("checkout")
                .setEventType(ChangeType.DEPLOY)
                .setOccurredAtEpochMillis(occurredAt.toEpochMilli())
                .setIdempotencyKey("deploy:checkout:1")
                .build();
        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://ict"))) {
            producer.send(new ProducerRecord<>(Topics.CHANGES, "tnt_ict:checkout", event));
        }
    }

    private void sendFeedback(String incidentId) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, "tnt_ict", "responder", 600_000));
        var response = rest.postForEntity(
                "/api/v1/incidents/" + incidentId + "/feedback",
                new HttpEntity<>(Map.of("verdict", "correct"), headers),
                Void.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
    }

    private void assertNoColumnHoldsRealTime() {
        List<Map<String, Object>> columns = jdbc.queryForList("SELECT table_name, column_name"
                + " FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND data_type = 'timestamp with time zone'");
        assertThat(columns).isNotEmpty();
        for (Map<String, Object> column : columns) {
            Long written = jdbc.queryForObject(
                    "SELECT count(" + column.get("column_name") + ") FROM " + column.get("table_name"), Long.class);
            assertThat(written).as("rows checked in %s", column).isPositive();
            Long leaked = jdbc.queryForObject(
                    "SELECT count(*) FROM " + column.get("table_name") + " WHERE " + column.get("column_name")
                            + " > '2002-01-01'",
                    Long.class);
            assertThat(leaked).as("%s", column).isZero();
        }
    }

    private String status(String incidentId) {
        return jdbc.queryForObject("SELECT status FROM incidents WHERE id = ?", String.class, incidentId);
    }

    private Instant incidentTime(String incidentId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM incidents WHERE id = ?", Timestamp.class, incidentId)
                .toInstant();
    }

    private Instant lastFiredAt(String incidentId) {
        return jdbc.queryForObject(
                        "SELECT last_fired_at FROM incident_series WHERE incident_id = ?", Timestamp.class, incidentId)
                .toInstant();
    }
}
