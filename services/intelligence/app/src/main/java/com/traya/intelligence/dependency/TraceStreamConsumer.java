package com.traya.intelligence.dependency;

import com.traya.schema.SignalAvroMapper;
import com.traya.schema.Topics;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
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
 * Feeds the dependency graph from traces.events. The graph is a derived,
 * approximate view: a fresh consumer group replays the topic from the
 * beginning on every boot — that replay IS the rebuild path (ADR-4), and
 * span-time-driven decay makes the result deterministic.
 */
@Component
class TraceStreamConsumer implements SmartLifecycle, Runnable, HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(TraceStreamConsumer.class);
    private static final long MAINTENANCE_INTERVAL_MILLIS = 5_000;

    private final KafkaConsumer<byte[], byte[]> consumer;
    private final KafkaAvroDeserializer deserializer;
    private final TraceEdgeExtractor extractor;
    private final DependencyGraph graph;
    private final com.traya.intelligence.registry.ServiceRegistry registry;
    private final Clock clock;
    private final Counter observed;
    private final Counter skipped;
    private final Thread thread = new Thread(this, "dependency-traces");
    private volatile boolean running;
    private long lastMaintenanceMillis;

    TraceStreamConsumer(
            @Value("${traya.kafka.bootstrap-servers}") String bootstrapServers,
            @Value("${traya.schema-registry.url}") String schemaRegistryUrl,
            TraceEdgeExtractor extractor,
            DependencyGraph graph,
            com.traya.intelligence.registry.ServiceRegistry registry,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.extractor = extractor;
        this.graph = graph;
        this.registry = registry;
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
                // fresh group per boot: replaying from earliest rebuilds the graph
                ConsumerConfig.GROUP_ID_CONFIG,
                "intelligence-dependency-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                true,
                ConsumerConfig.MAX_POLL_RECORDS_CONFIG,
                2000,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                ByteArrayDeserializer.class));
        this.observed = Counter.builder("traya_dependency_spans_observed_total").register(meterRegistry);
        this.skipped = Counter.builder("traya_dependency_spans_skipped_total").register(meterRegistry);
        meterRegistry.gauge("traya_dependency_buffered_traces", extractor, TraceEdgeExtractor::bufferedTraces);
    }

    @Override
    public void run() {
        try {
            consumer.subscribe(List.of(Topics.TRACES));
            while (running) {
                for (ConsumerRecord<byte[], byte[]> record : consumer.poll(Duration.ofMillis(500))) {
                    try {
                        var signal = SignalAvroMapper.fromAvro((com.traya.schema.avro.Signal)
                                deserializer.deserialize(record.topic(), record.value()));
                        register(signal);
                        extractor.observe(signal).forEach(graph::observe);
                        observed.increment();
                    } catch (Exception e) {
                        // poison records are already DLQ'd by the stream-processor path
                        skipped.increment();
                    }
                }
                maintain();
            }
        } catch (WakeupException e) {
            if (running) {
                throw e;
            }
        } finally {
            consumer.close();
        }
    }

    // best-effort: service discovery must never block graph building
    private void register(com.traya.telemetry.Signal signal) {
        try {
            registry.ensureService(signal.tenantId(), signal.serviceName());
        } catch (RuntimeException e) {
            log.debug("service registration deferred for {}: {}", signal.serviceName(), e.toString());
        }
    }

    private void maintain() {
        long now = clock.millis();
        if (now - lastMaintenanceMillis >= MAINTENANCE_INTERVAL_MILLIS) {
            extractor.flush(now);
            graph.prune(now);
            lastMaintenanceMillis = now;
        }
    }

    @Override
    public void start() {
        running = true;
        thread.setUncaughtExceptionHandler((t, e) -> log.error("consumer thread {} died", t.getName(), e));
        thread.start();
        log.info("dependency trace consumer started");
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
