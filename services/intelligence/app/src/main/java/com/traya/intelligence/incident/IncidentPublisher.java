package com.traya.intelligence.incident;

import com.traya.schema.Topics;
import com.traya.schema.avro.IncidentEvent;
import com.traya.schema.avro.IncidentEventKind;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Lifecycle notifications on incidents.events. Postgres is the incident's
 * source of truth; a lost notification delays analysis, never loses data.
 *
 * <p>Publication blocks on the broker acknowledgement and throws on failure.
 * Its only caller is the outbox relay, which must not mark a row published
 * unless it was — a fire-and-forget send would lose the event silently.
 */
@Component
public class IncidentPublisher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(IncidentPublisher.class);
    private static final int PUBLISH_TIMEOUT_SECONDS = 15;

    private final Producer<String, Object> producer;
    private final Counter published;

    IncidentPublisher(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            MeterRegistry meterRegistry) {
        this.producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrapServers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                schemaRegistryUrl,
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                true,
                ProducerConfig.ACKS_CONFIG,
                "all",
                ProducerConfig.MAX_BLOCK_MS_CONFIG,
                2000));
        this.published =
                Counter.builder("traya_incident_events_published_total").register(meterRegistry);
    }

    /**
     * Publishes one lifecycle event and waits for the broker to acknowledge it.
     *
     * @throws IllegalStateException if the broker did not accept the record
     */
    public void publish(String tenantId, String incidentId, IncidentEventKind kind, Map<String, String> detail) {
        IncidentEvent event = IncidentEvent.newBuilder()
                .setTenantId(tenantId)
                .setIncidentId(incidentId)
                .setKind(kind)
                .setOccurredAtEpochMillis(System.currentTimeMillis())
                .setDetail(detail)
                .build();
        try {
            producer.send(new ProducerRecord<>(Topics.INCIDENTS, tenantId, event))
                    .get(PUBLISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            published.increment();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted publishing " + incidentId + " " + kind, e);
        } catch (ExecutionException | TimeoutException e) {
            log.error("incident event publish failed for {} {}", incidentId, kind, e);
            throw new IllegalStateException("publish failed for " + incidentId + " " + kind, e);
        }
    }

    @Override
    public void destroy() {
        producer.close();
    }
}
