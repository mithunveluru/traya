package com.traya.streamprocessor;

import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Rolling per-series sample windows in Redis for the detection engine's
 * median+MAD baselines. Best-effort: this is derived hot state, rebuildable
 * by replaying Kafka, so a Redis hiccup must never stall ingestion.
 */
@Component
class DetectorWindowWriter {

    // ponytail: fixed window of 720 samples / 2h ttl, config when detection tuning starts
    static final int WINDOW_SIZE = 720;
    private static final Duration TTL = Duration.ofHours(2);

    private static final Logger log = LoggerFactory.getLogger(DetectorWindowWriter.class);

    private final StringRedisTemplate redis;
    private final Counter failures;

    DetectorWindowWriter(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.failures =
                Counter.builder("traya_processor_window_write_failures_total").register(meterRegistry);
    }

    static String key(Signal s) {
        return "win:" + s.tenantId() + ":" + s.serviceName() + ":" + s.name();
    }

    void record(List<Signal> signals) {
        List<Signal> metrics =
                signals.stream().filter(s -> s.type() == SignalType.METRIC).toList();
        if (metrics.isEmpty()) {
            return;
        }
        try {
            redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
                var commands = connection.listCommands();
                for (Signal s : metrics) {
                    byte[] key = key(s).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    byte[] entry =
                            (s.timestampUnixNano() + ":" + s.value()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    commands.lPush(key, entry);
                    commands.lTrim(key, 0, WINDOW_SIZE - 1);
                    connection.keyCommands().expire(key, TTL.toSeconds());
                }
                return null;
            });
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("detector window update failed, windows rebuild from replay", e);
        }
    }
}
