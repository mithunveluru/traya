package com.traya.intelligence.registry;

import com.traya.schema.Topics;
import com.traya.telemetry.ChangeEvents;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * change.events → control plane. Intelligence owns Postgres writes
 * (ARCHITECTURE §2.3); offsets commit only after the row is durable, and the
 * unique idempotency key makes redelivery a no-op.
 */
@Component
class ChangeEventsConsumer implements SmartLifecycle, Runnable, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(ChangeEventsConsumer.class);
    private static final long MAX_BACKOFF_MILLIS = 30_000;

    private final KafkaConsumer<byte[], byte[]> consumer;
    private final KafkaAvroDeserializer deserializer;
    private final ServiceRegistry registry;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Counter stored;
    private final Counter skipped;
    private final Thread thread = new Thread(this, "change-events");
    private volatile boolean running;

    ChangeEventsConsumer(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            ServiceRegistry registry,
            JdbcTemplate jdbc,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.clock = clock;
        this.deserializer = new KafkaAvroDeserializer();
        this.deserializer.configure(
                Map.of(
                        KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                        schemaRegistryUrl,
                        KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG,
                        true),
                false);
        this.consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrapServers,
                ConsumerConfig.GROUP_ID_CONFIG,
                "intelligence-changes",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.ByteArrayDeserializer.class));
        this.stored = Counter.builder("traya_changes_stored_total").register(meterRegistry);
        this.skipped = Counter.builder("traya_changes_skipped_total").register(meterRegistry);
    }

    @Override
    public void run() {
        long backoffMillis = 1_000;
        try {
            consumer.subscribe(List.of(Topics.CHANGES));
            while (running) {
                ConsumerRecords<byte[], byte[]> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) {
                    continue;
                }
                try {
                    records.forEach(this::store);
                    consumer.commitSync();
                    backoffMillis = 1_000;
                } catch (org.springframework.dao.DataAccessException storeFailure) {
                    log.warn(
                            "change event store failed, replaying after {}ms: {}",
                            backoffMillis,
                            storeFailure.toString());
                    for (TopicPartition partition : records.partitions()) {
                        consumer.seek(
                                partition, records.records(partition).get(0).offset());
                    }
                    sleep(backoffMillis);
                    backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
                }
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } finally {
            consumer.close();
        }
    }

    private void store(ConsumerRecord<byte[], byte[]> record) {
        com.traya.schema.avro.ChangeEvent event;
        try {
            event = (com.traya.schema.avro.ChangeEvent) deserializer.deserialize(record.topic(), record.value());
        } catch (RuntimeException poison) {
            // poison records: skip and count, the raw record stays in the topic
            skipped.increment();
            log.warn("unreadable change event at {}[{}]@{}", record.topic(), record.partition(), record.offset());
            return;
        }
        try {
            String tenantId = event.getTenantId().toString();
            String serviceId =
                    registry.ensureService(tenantId, event.getServiceName().toString());
            String idempotencyKey = event.getIdempotencyKey().toString();
            int inserted = jdbc.update(
                    "INSERT INTO events (id, tenant_id, service_id, event_type, version, payload, occurred_at,"
                            + " idempotency_key, created_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)"
                            + " ON CONFLICT (idempotency_key) DO NOTHING",
                    ChangeEvents.idFor(idempotencyKey),
                    tenantId,
                    serviceId,
                    event.getEventType().name().toLowerCase(Locale.ROOT),
                    event.getVersion() == null ? null : event.getVersion().toString(),
                    payloadJson(event),
                    new Timestamp(event.getOccurredAtEpochMillis()),
                    idempotencyKey,
                    Timestamp.from(clock.instant()));
            if (inserted > 0) {
                stored.increment();
            }
        } catch (org.springframework.dao.DataAccessException storeFailure) {
            // transient: propagate so the batch replays
            throw storeFailure;
        } catch (RuntimeException bad) {
            // malformed event must not stall the change log
            skipped.increment();
            log.error("change event store failed, skipping offset {}", record.offset(), bad);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private String payloadJson(com.traya.schema.avro.ChangeEvent event) {
        var payload = new java.util.HashMap<String, String>();
        event.getPayload().forEach((k, v) -> payload.put(k.toString(), v.toString()));
        try {
            return JSON.writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return "{}";
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    @Override
    public void start() {
        running = true;
        thread.setUncaughtExceptionHandler((t, e) -> log.error("consumer thread {} died", t.getName(), e));
        thread.start();
    }

    @Override
    public Health health() {
        return running && !thread.isAlive()
                ? Health.down().withDetail("thread", thread.getName()).build()
                : Health.up().build();
    }

    @Override
    public void stop() {
        running = false;
        consumer.wakeup();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
