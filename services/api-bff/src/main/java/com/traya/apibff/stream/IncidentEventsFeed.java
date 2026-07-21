package com.traya.apibff.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.schema.Topics;
import com.traya.schema.avro.IncidentEvent;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * incidents.events → connected dashboards. A live feed, not a store: each
 * instance reads from `latest` with its own group, and Postgres remains the
 * source of truth a reconnecting client re-queries.
 */
@Component
class IncidentEventsFeed implements SmartLifecycle, Runnable, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(IncidentEventsFeed.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final KafkaConsumer<byte[], byte[]> consumer;
    private final KafkaAvroDeserializer deserializer;
    private final IncidentStreamHandler handler;
    private final Thread thread = new Thread(this, "incident-ws-feed");
    private volatile boolean running;

    IncidentEventsFeed(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            IncidentStreamHandler handler) {
        this.handler = handler;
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
                "api-bff-ws-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "latest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                true,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class));
    }

    @Override
    public void run() {
        try {
            consumer.subscribe(List.of(Topics.INCIDENTS));
            while (running) {
                for (ConsumerRecord<byte[], byte[]> record : consumer.poll(Duration.ofMillis(500))) {
                    push(record);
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

    private void push(ConsumerRecord<byte[], byte[]> record) {
        try {
            IncidentEvent event = (IncidentEvent) deserializer.deserialize(record.topic(), record.value());
            Map<String, Object> payload = new HashMap<>();
            payload.put("incident_id", event.getIncidentId().toString());
            payload.put("kind", event.getKind().name());
            payload.put("occurred_at_millis", event.getOccurredAtEpochMillis());
            Map<String, String> detail = new HashMap<>();
            event.getDetail().forEach((k, v) -> detail.put(k.toString(), v.toString()));
            payload.put("detail", detail);
            handler.broadcast(event.getTenantId().toString(), JSON.writeValueAsString(payload));
        } catch (Exception e) {
            log.warn("unpushable incident event at offset {}: {}", record.offset(), e.toString());
        }
    }

    @Override
    public void start() {
        running = true;
        thread.setUncaughtExceptionHandler((t, e) -> log.error("consumer thread {} died", t.getName(), e));
        thread.start();
    }

    /** A dead feed means dashboards stop receiving live incidents; readiness must reflect that. */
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
