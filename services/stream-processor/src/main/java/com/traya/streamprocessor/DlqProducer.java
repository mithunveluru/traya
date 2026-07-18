package com.traya.streamprocessor;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Routes poison records to traya.dlq.* with the failure reason, never blocking the stream. */
@Component
class DlqProducer implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DlqProducer.class);

    private final Producer<byte[], byte[]> producer;
    private final Counter dlqCounter;

    DlqProducer(@Value("${traya.kafka.bootstrap-servers}") String bootstrapServers, MeterRegistry meterRegistry) {
        this.producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrapServers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                ByteArraySerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG,
                ByteArraySerializer.class,
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                true,
                ProducerConfig.ACKS_CONFIG,
                "all"));
        this.dlqCounter = Counter.builder("traya_processor_records_dlq_total").register(meterRegistry);
    }

    void send(ConsumerRecord<byte[], byte[]> record, Exception cause) {
        ProducerRecord<byte[], byte[]> dlqRecord =
                new ProducerRecord<>("traya.dlq." + record.topic(), record.key(), record.value());
        dlqRecord
                .headers()
                .add("dlq.error", truncate(cause.toString()).getBytes(StandardCharsets.UTF_8))
                .add(
                        "dlq.source.partition",
                        Integer.toString(record.partition()).getBytes(StandardCharsets.UTF_8))
                .add("dlq.source.offset", Long.toString(record.offset()).getBytes(StandardCharsets.UTF_8));
        producer.send(dlqRecord, (metadata, error) -> {
            if (error != null) {
                // record stays replayable in the source topic, losing the dlq copy is acceptable
                log.error(
                        "dlq publish failed for {}[{}]@{}", record.topic(), record.partition(), record.offset(), error);
            }
        });
        dlqCounter.increment();
        log.warn(
                "poison record routed to dlq: topic={} partition={} offset={} cause={}",
                record.topic(),
                record.partition(),
                record.offset(),
                cause.toString());
    }

    private static String truncate(String s) {
        return s.length() > 512 ? s.substring(0, 512) : s;
    }

    @Override
    public void destroy() {
        producer.close();
    }
}
