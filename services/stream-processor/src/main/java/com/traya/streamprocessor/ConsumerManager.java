package com.traya.streamprocessor;

import com.traya.schema.Topics;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Starts one consumer loop per telemetry topic; KafkaConsumer is single-threaded by contract. */
@Component
class ConsumerManager implements SmartLifecycle, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(ConsumerManager.class);

    private final String bootstrapServers;
    private final String schemaRegistryUrl;
    private final ClickHouseSignalWriter writer;
    private final DetectorWindowWriter windows;
    private final DlqProducer dlq;
    private final MeterRegistry meterRegistry;
    private final List<TelemetryConsumerLoop> loops = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;

    ConsumerManager(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            ClickHouseSignalWriter writer,
            DetectorWindowWriter windows,
            DlqProducer dlq,
            MeterRegistry meterRegistry) {
        this.bootstrapServers = bootstrapServers;
        this.schemaRegistryUrl = schemaRegistryUrl;
        this.writer = writer;
        this.windows = windows;
        this.dlq = dlq;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public void start() {
        for (String topic : List.of(Topics.METRICS, Topics.LOGS, Topics.TRACES)) {
            KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();
            deserializer.configure(
                    Map.of(
                            KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG,
                            schemaRegistryUrl,
                            KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG,
                            true),
                    false);
            var consumer = new KafkaConsumer<byte[], byte[]>(Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                    bootstrapServers,
                    ConsumerConfig.GROUP_ID_CONFIG,
                    "stream-processor",
                    ConsumerConfig.CLIENT_ID_CONFIG,
                    "stream-processor-" + topic,
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                    false,
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                    "earliest",
                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG,
                    2000,
                    ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                    ByteArrayDeserializer.class,
                    ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                    ByteArrayDeserializer.class));
            TelemetryConsumerLoop loop =
                    new TelemetryConsumerLoop(topic, consumer, deserializer, writer, windows, dlq, meterRegistry);
            loops.add(loop);
            Thread thread = new Thread(loop, "consumer-" + topic);
            thread.setUncaughtExceptionHandler((t, e) -> log.error("consumer thread {} died", t.getName(), e));
            threads.add(thread);
            thread.start();
        }
        running = true;
    }

    /** A dead consumer thread means telemetry writes silently stopped; readiness must reflect that. */
    @Override
    public Health health() {
        if (!running) {
            return Health.up().build();
        }
        for (Thread thread : threads) {
            if (!thread.isAlive()) {
                return Health.down().withDetail("thread", thread.getName()).build();
            }
        }
        return Health.up().build();
    }

    @Override
    public void stop() {
        loops.forEach(TelemetryConsumerLoop::shutdown);
        for (Thread thread : threads) {
            try {
                thread.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
