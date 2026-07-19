package com.traya.intelligence.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.intelligence.correlation.ChangeEventSource;
import com.traya.schema.Topics;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** change.events → registry + events table, deduped, visible to correlation's reader. */
@Testcontainers
// close the context (and its background loops) with the containers it points at
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "traya.schema-registry.url=mock://cit")
class ChangeEventFlowIntegrationTest {

    private static final long OCCURRED_AT = System.currentTimeMillis() - 2 * 60_000;

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        applyMigration();
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    static void applyMigration() throws Exception {
        String sql = java.nio.file.Files.readString(
                java.nio.file.Path.of("../../../infrastructure/migrations/postgres/V1__control_plane.sql"));
        try (var connection = java.sql.DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ChangeEventSource changeEventSource;

    private void produce(String idempotencyKey) {
        var event = com.traya.schema.avro.ChangeEvent.newBuilder()
                .setTenantId("tnt_it")
                .setServiceName("payment")
                .setEventType(com.traya.schema.avro.ChangeType.DEPLOY)
                .setVersion("v2.3.1")
                .setPayload(Map.of("commit", "abc123"))
                .setOccurredAtEpochMillis(OCCURRED_AT)
                .setIdempotencyKey(idempotencyKey)
                .build();
        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://cit"))) {
            producer.send(new ProducerRecord<>(Topics.CHANGES, "tnt_it:payment", event));
            producer.flush();
        }
    }

    // regression: the live demo hit an FK violation when the service row predated the registry
    @Test
    void eventForPreRegisteredServiceUsesTheExistingId() {
        jdbc.update("INSERT INTO tenants (id, name) VALUES ('tnt_it', 'it') ON CONFLICT DO NOTHING");
        jdbc.update("INSERT INTO services (id, tenant_id, name) VALUES ('svc_manual', 'tnt_it', 'legacy-svc')"
                + " ON CONFLICT DO NOTHING");
        var event = com.traya.schema.avro.ChangeEvent.newBuilder()
                .setTenantId("tnt_it")
                .setServiceName("legacy-svc")
                .setEventType(com.traya.schema.avro.ChangeType.CONFIG)
                .setOccurredAtEpochMillis(OCCURRED_AT)
                .setIdempotencyKey("config:legacy:1")
                .build();
        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://cit"))) {
            producer.send(new ProducerRecord<>(Topics.CHANGES, "tnt_it:legacy-svc", event));
            producer.flush();
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForList(
                        "SELECT service_id FROM events WHERE idempotency_key = 'config:legacy:1'", String.class))
                .containsExactly("svc_manual"));
    }

    @Test
    void duplicateDeliveriesYieldOneRowAndRegisterTheService() {
        produce("deploy:payment:v2.3.1");
        produce("deploy:payment:v2.3.1");
        produce("deploy:payment:v2.3.1-other");

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM events WHERE idempotency_key LIKE 'deploy:payment:%'", Long.class))
                .isEqualTo(2));
        // three deliveries, two idempotency keys, two rows: dedup held
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM events WHERE idempotency_key = 'deploy:payment:v2.3.1'", Long.class))
                .isEqualTo(1);

        // service auto-registered from the change event
        Map<String, Object> service =
                jdbc.queryForMap("SELECT id, name FROM services WHERE tenant_id = 'tnt_it' AND name = 'payment'");
        assertThat(service.get("name")).isEqualTo("payment");

        // and the row surfaces through the exact reader correlation uses for candidates
        var changes = changeEventSource.changesBetween(
                "tnt_it", Set.of("payment"), OCCURRED_AT - 60_000, OCCURRED_AT + 60_000);
        assertThat(changes).hasSize(2);
        assertThat(changes.get(0).service()).isEqualTo("payment");
        assertThat(changes.get(0).eventType()).isEqualTo("deploy");
        assertThat(changes.get(0).occurredAtMillis()).isEqualTo(OCCURRED_AT);
    }
}
