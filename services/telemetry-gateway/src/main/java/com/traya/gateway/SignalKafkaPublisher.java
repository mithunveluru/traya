package com.traya.gateway;

import com.traya.schema.SignalAvroMapper;
import com.traya.schema.Topics;
import com.traya.telemetry.PartitionKeys;
import com.traya.telemetry.Signal;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Idempotent Avro producer; keys follow the ARCHITECTURE §3.2 partition strategy. */
@Component
class SignalKafkaPublisher implements DisposableBean {

    private final Producer<String, Object> producer;

    SignalKafkaPublisher(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl) {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
        config.put(KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG, schemaRegistryUrl);
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        config.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        // bounded block: buffer exhaustion surfaces as an error instead of hanging ingest
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000);
        this.producer = new KafkaProducer<>(config);
    }

    Mono<Void> publishChange(String tenantId, String serviceName, com.traya.schema.avro.ChangeEvent event) {
        return send(new ProducerRecord<>(Topics.CHANGES, PartitionKeys.forChangeEvent(tenantId, serviceName), event));
    }

    Mono<Void> publish(Signal signal) {
        return send(new ProducerRecord<>(
                Topics.forSignal(signal.type()), PartitionKeys.forSignal(signal), SignalAvroMapper.toAvro(signal)));
    }

    private Mono<Void> send(ProducerRecord<String, Object> record) {
        return Mono.<Void>create(sink -> producer.send(record, (metadata, error) -> {
                    if (error != null) {
                        sink.error(error);
                    } else {
                        sink.success();
                    }
                }))
                // send() can block on metadata or a full buffer, keep it off event-loop threads
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public void destroy() {
        producer.close();
    }
}
