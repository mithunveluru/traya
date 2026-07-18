package com.traya.streamprocessor;

import com.traya.schema.SignalAvroMapper;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One poll loop per topic. Offsets commit only after a successful ClickHouse
 * write; a store failure seeks back to the batch start and backs off, so
 * recovery is replay and the idempotency keys make replay a no-op. Poison
 * records go to the DLQ and never stall the stream.
 */
class TelemetryConsumerLoop implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(TelemetryConsumerLoop.class);
    private static final Duration POLL = Duration.ofMillis(500);
    private static final long INITIAL_BACKOFF_MS = 1_000;
    private static final long MAX_BACKOFF_MS = 30_000;

    private final String topic;
    private final Consumer<byte[], byte[]> consumer;
    private final KafkaAvroDeserializer deserializer;
    private final ClickHouseSignalWriter writer;
    private final DetectorWindowWriter windows;
    private final DlqProducer dlq;
    private final Counter written;
    private volatile boolean running = true;

    TelemetryConsumerLoop(
            String topic,
            Consumer<byte[], byte[]> consumer,
            KafkaAvroDeserializer deserializer,
            ClickHouseSignalWriter writer,
            DetectorWindowWriter windows,
            DlqProducer dlq,
            MeterRegistry meterRegistry) {
        this.topic = topic;
        this.consumer = consumer;
        this.deserializer = deserializer;
        this.writer = writer;
        this.windows = windows;
        this.dlq = dlq;
        this.written = Counter.builder("traya_processor_records_written_total")
                .tag("topic", topic)
                .register(meterRegistry);
    }

    void shutdown() {
        running = false;
        consumer.wakeup();
    }

    @Override
    public void run() {
        long backoffMs = INITIAL_BACKOFF_MS;
        try {
            consumer.subscribe(List.of(topic));
            while (running) {
                ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL);
                if (records.isEmpty()) {
                    continue;
                }
                List<Signal> batch = decode(records);
                try {
                    writer.write(batch);
                    windows.record(batch);
                    consumer.commitSync();
                    written.increment(batch.size());
                    backoffMs = INITIAL_BACKOFF_MS;
                } catch (RuntimeException storeFailure) {
                    log.warn(
                            "store write failed for {} ({} records), replaying after {}ms: {}",
                            topic,
                            batch.size(),
                            backoffMs,
                            storeFailure.toString());
                    seekToBatchStart(records);
                    sleep(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, MAX_BACKOFF_MS);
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

    private List<Signal> decode(ConsumerRecords<byte[], byte[]> records) {
        List<Signal> batch = new ArrayList<>();
        for (ConsumerRecord<byte[], byte[]> record : records) {
            try {
                Signal signal = SignalAvroMapper.fromAvro(
                        (com.traya.schema.avro.Signal) deserializer.deserialize(record.topic(), record.value()));
                if (signal.type() == SignalType.METRIC && signal.value() == null) {
                    throw new IllegalArgumentException("metric signal without value");
                }
                if (signal.idempotencyKey() == null || signal.idempotencyKey().isBlank()) {
                    throw new IllegalArgumentException("signal without idempotency key");
                }
                batch.add(signal);
            } catch (Exception poison) {
                dlq.send(record, poison);
            }
        }
        return batch;
    }

    private void seekToBatchStart(ConsumerRecords<byte[], byte[]> records) {
        for (TopicPartition partition : records.partitions()) {
            consumer.seek(partition, records.records(partition).get(0).offset());
        }
    }

    // bounded well below max.poll.interval.ms so backoff never triggers a rebalance
    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }
}
