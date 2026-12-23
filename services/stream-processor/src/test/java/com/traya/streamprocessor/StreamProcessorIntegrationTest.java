package com.traya.streamprocessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.traya.schema.SignalAvroMapper;
import com.traya.schema.Topics;
import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.IdempotencyKeys;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** End-to-end: Kafka → consumer loops → ClickHouse + Redis windows, with DLQ and outage replay. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"traya.schema-registry.url=mock://spit", "spring.datasource.hikari.connection-timeout=3000"})
class StreamProcessorIntegrationTest {

    private static final long TS = System.currentTimeMillis() * 1_000_000L;

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    // same image and env shape as infrastructure/docker/docker-compose.yml
    @Container
    static final GenericContainer<?> CLICKHOUSE = new GenericContainer<>(
                    DockerImageName.parse("clickhouse/clickhouse-server:24.8"))
            .withEnv("CLICKHOUSE_USER", "traya")
            .withEnv("CLICKHOUSE_PASSWORD", "traya")
            .withEnv("CLICKHOUSE_DB", "traya")
            .withExposedPorts(8123)
            .waitingFor(org.testcontainers.containers.wait.strategy.Wait.forHttp("/ping")
                    .forPort(8123));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        applyMigration();
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        // short socket timeout so the outage test fails fast instead of hanging
        registry.add("spring.datasource.url", () -> clickhouseUrl() + "?socket_timeout=5000&connect_timeout=2000");
        registry.add("spring.datasource.username", () -> "traya");
        registry.add("spring.datasource.password", () -> "traya");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    static String clickhouseUrl() {
        return "jdbc:clickhouse://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123) + "/traya";
    }

    // the real migration file, so schema drift breaks this test
    static void applyMigration() throws Exception {
        String sql = java.nio.file.Files.readString(
                java.nio.file.Path.of("../../infrastructure/migrations/clickhouse/001_telemetry.sql"));
        try (Connection connection = DriverManager.getConnection(clickhouseUrl(), "traya", "traya");
                Statement statement = connection.createStatement()) {
            for (String stmt : sql.split(";")) {
                if (!stmt.isBlank()) {
                    statement.execute(stmt);
                }
            }
        }
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    private static Signal signal(SignalType type, String name) {
        Signal.Builder builder = Signal.builder()
                .tenantId("tnt_it")
                .serviceName("it-svc")
                .type(type)
                .name(name)
                .timestampUnixNano(TS)
                .attributes(Map.of("k", "v"));
        switch (type) {
            case METRIC -> builder.value(7.5);
            case LOG -> builder.body("boom").attributes(Map.of("severity", "ERROR"));
            case TRACE ->
                builder.traceId("4bf92f3577b34da6a3ce929d0e0e4736")
                        .spanId("00f067aa0ba902b7")
                        .durationNanos(1_000_000L)
                        .statusCode("ERROR");
            default -> throw new IllegalArgumentException("unexpected type " + type);
        }
        Signal s = builder.build();
        return s.withIdempotencyKey(IdempotencyKeys.forSignal(s));
    }

    private void produce(Signal s) {
        try (var producer = new KafkaProducer<String, Object>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                "mock://spit"))) {
            producer.send(new ProducerRecord<>(
                    Topics.forSignal(s.type()), s.tenantId() + ":" + s.serviceName(), SignalAvroMapper.toAvro(s)));
            producer.flush();
        }
    }

    private void produceRaw(String topic, byte[] value) {
        try (var producer = new KafkaProducer<byte[], byte[]>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class))) {
            producer.send(new ProducerRecord<>(topic, null, value));
            producer.flush();
        }
    }

    private long count(String table, String name) {
        return jdbc.queryForObject("SELECT count() FROM " + table + " FINAL WHERE name = ?", Long.class, name);
    }

    @Test
    void allThreeSignalTypesLandQueryable() {
        produce(signal(SignalType.METRIC, "it.metric"));
        produce(signal(SignalType.LOG, "log"));
        produce(signal(SignalType.TRACE, "it.span"));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(count("metrics", "it.metric")).isEqualTo(1);
            assertThat(count("logs", "log")).isEqualTo(1);
            assertThat(count("spans", "it.span")).isEqualTo(1);
        });

        Map<String, Object> metric = jdbc.queryForMap("SELECT value, attributes FROM metrics WHERE name = 'it.metric'");
        assertThat(metric.get("value")).isEqualTo(7.5);
        assertThat(metric.get("attributes").toString()).contains("k=v");
        String severity = jdbc.queryForObject("SELECT severity FROM logs WHERE name = 'log'", String.class);
        assertThat(severity).isEqualTo("ERROR");

        String chunk =
                DetectorWindows.chunkKey("tnt_it", "it-svc", "it.metric{k=v}", DetectorWindows.chunk(TS / 1_000_000));
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() ->
                        assertThat(redis.opsForHash().entries(chunk)).isEqualTo(Map.of(Long.toString(TS), "7.5")));
        assertThat(redis.getExpire(chunk)).isPositive();
        assertThat(redis.opsForZSet().score("wins:tnt_it:it-svc", "it.metric{k=v}"))
                .isEqualTo(TS / 1_000_000);
        assertThat(redis.opsForZSet().score("wins", "tnt_it:it-svc")).isNotNull();
    }

    @Test
    void doubleDeliveryProducesNoDuplicates() {
        Signal s = signal(SignalType.METRIC, "it.dup");
        produce(s);
        produce(s);
        // same partition key, so the sentinel proves both duplicates were consumed first
        produce(signal(SignalType.METRIC, "it.dup.sentinel"));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(count("metrics", "it.dup.sentinel"))
                .isEqualTo(1));
        // FINAL collapses replacing-merge-tree rows sharing the idempotency key
        assertThat(count("metrics", "it.dup")).isEqualTo(1);
        // the window store sees both deliveries and must not count them twice either
        String chunk =
                DetectorWindows.chunkKey("tnt_it", "it-svc", "it.dup{k=v}", DetectorWindows.chunk(TS / 1_000_000));
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(redis.opsForHash().size(chunk)).isEqualTo(1));
    }

    @Test
    void poisonRecordGoesToDlqWithoutStallingTheStream() {
        produceRaw(Topics.METRICS, "not-avro-at-all".getBytes());
        produce(signal(SignalType.METRIC, "it.after.poison"));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(count("metrics", "it.after.poison"))
                .isEqualTo(1));

        try (var consumer = new KafkaConsumer<byte[], byte[]>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG,
                "dlq-check-" + System.nanoTime(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class))) {
            consumer.subscribe(List.of("traya.dlq.metrics.events"));
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                var records = consumer.poll(Duration.ofMillis(500));
                assertThat(records.count()).isGreaterThanOrEqualTo(1);
                var record = records.iterator().next();
                assertThat(new String(record.value())).isEqualTo("not-avro-at-all");
                Header error = record.headers().lastHeader("dlq.error");
                assertThat(error).isNotNull();
                assertThat(new String(error.value())).contains("Serialization");
            });
        }
    }

    @Test
    void clickhouseOutagePausesConsumptionAndReplaysOnRecovery() throws Exception {
        CLICKHOUSE
                .getDockerClient()
                .pauseContainerCmd(CLICKHOUSE.getContainerId())
                .exec();
        try {
            produce(signal(SignalType.LOG, "it.outage"));
            // give the consumer time to attempt, fail, and enter replay backoff
            Thread.sleep(8_000);
        } finally {
            CLICKHOUSE
                    .getDockerClient()
                    .unpauseContainerCmd(CLICKHOUSE.getContainerId())
                    .exec();
        }

        // nothing lost, nothing incorrectly DLQ'd: the record lands after recovery
        await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> assertThat(
                        jdbc.queryForObject("SELECT count() FROM logs FINAL WHERE name = 'it.outage'", Long.class))
                .isEqualTo(1));
    }
}
