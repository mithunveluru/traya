package com.traya.intelligence.dependency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.schema.SignalAvroMapper;
import com.traya.schema.Topics;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import com.traya.telemetry.IdempotencyKeys;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Traces in Kafka become a queryable, snapshotted dependency graph. */
@Testcontainers
// close the context (and its background loops) with the containers it points at
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"traya.schema-registry.url=mock://dit", "traya.dependency.snapshot-interval-ms=1000"})
class DependencyGraphIntegrationTest {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("traya.auth.secret", () -> TokenMint.TEST_SECRET);
        applyMigration();
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    // the real control-plane migration, so schema drift breaks this test
    static void applyMigration() throws Exception {
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    private static Signal span(
            String service, String spanId, String parentSpanId, String status, Map<String, String> attributes) {
        Signal s = Signal.builder()
                .tenantId("tnt_it")
                .serviceName(service)
                .type(SignalType.TRACE)
                .name("op")
                .timestampUnixNano(System.currentTimeMillis() * 1_000_000L)
                .traceId("aaaabbbbccccddddeeeeffff00001111")
                .spanId(spanId)
                .parentSpanId(parentSpanId)
                .durationNanos(5_000_000L)
                .statusCode(status)
                .attributes(attributes)
                .build();
        return s.withIdempotencyKey(IdempotencyKeys.forSignal(s));
    }

    private void produce(Signal s) {
        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://dit"))) {
            producer.send(new ProducerRecord<>(Topics.TRACES, s.traceId(), SignalAvroMapper.toAvro(s)));
            producer.flush();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void tracesBecomeQueryableGraphAndPostgresSnapshot() throws Exception {
        produce(span("svc-a", "p1", null, "OK", Map.of()));
        produce(span("svc-b", "c1", "p1", "ERROR", Map.of("db.system", "postgres")));

        // graph queryable over the internal api
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertThat(graphFor("tnt_it").get("edges").toString())
                    .contains("svc-a")
                    .contains("svc-b");
        });
        Map<String, Object> body = graphFor("tnt_it");
        var edges = (java.util.List<Map<String, Object>>) body.get("edges");
        var ab = edges.stream()
                .filter(e -> e.get("caller").equals("svc-a") && e.get("callee").equals("svc-b"))
                .findFirst()
                .orElseThrow();
        assertThat((double) ab.get("weight")).isGreaterThan(0);
        assertThat((double) ab.get("errorRate")).isEqualTo(1.0);
        assertThat(edges.stream().anyMatch(e -> e.get("callee").equals("db:postgres")))
                .isTrue();
        var nodes = (java.util.List<Map<String, Object>>) body.get("nodes");
        var svcB = nodes.stream()
                .filter(n -> n.get("name").equals("svc-b"))
                .findFirst()
                .orElseThrow();
        assertThat((double) svcB.get("health")).isLessThan(1.0);
        assertThat(nodes.stream()
                        .filter(n -> n.get("name").equals("db:postgres"))
                        .findFirst()
                        .orElseThrow()
                        .get("type"))
                .isEqualTo("resource");

        // snapshot lands in postgres
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM service_edges WHERE tenant_id = 'tnt_it'"
                                + " AND caller = 'svc-a' AND callee = 'svc-b'",
                        Long.class))
                .isEqualTo(1));

        // tenant scoping comes from the token claim, not the request
        assertThat(graphFor("tnt_other").get("edges").toString()).isEqualTo("[]");
    }

    @Test
    void unauthenticatedGraphReadsAreRejected() {
        assertThat(rest.getForEntity("/api/v1/dependencies", String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(401);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> graphFor(String tenant) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(TokenMint.mint(TokenMint.TEST_SECRET, tenant, "viewer", 600_000));
        return rest.exchange("/api/v1/dependencies", HttpMethod.GET, new HttpEntity<>(headers), Map.class)
                .getBody();
    }
}
