package com.traya.intelligence.incident;

import com.traya.schema.Topics;
import com.traya.schema.avro.IncidentEvent;
import com.traya.schema.avro.IncidentEventKind;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Map;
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
 */
@Component
public class IncidentPublisher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(IncidentPublisher.class);

    private final Producer<String, Object> producer;
    private final Clock clock;
    private final Counter published;

    IncidentPublisher(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            Clock clock,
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
        this.clock = clock;
        this.published =
                Counter.builder("traya_incident_events_published_total").register(meterRegistry);
    }

    public void publish(String tenantId, String incidentId, IncidentEventKind kind, Map<String, String> detail) {
        IncidentEvent event = IncidentEvent.newBuilder()
                .setTenantId(tenantId)
                .setIncidentId(incidentId)
                .setKind(kind)
                .setOccurredAtEpochMillis(clock.millis())
                .setDetail(detail)
                .build();
        producer.send(new ProducerRecord<>(Topics.INCIDENTS, tenantId, event), (metadata, error) -> {
            if (error != null) {
                log.error("incident event publish failed for {} {}", incidentId, kind, error);
            } else {
                published.increment();
            }
        });
    }

    @Override
    public void destroy() {
        producer.close();
    }
}
