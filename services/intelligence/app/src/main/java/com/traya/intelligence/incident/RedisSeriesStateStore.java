package com.traya.intelligence.incident;

import com.traya.intelligence.detection.SeriesState;
import com.traya.intelligence.detection.SeriesStateStore;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Detector state in Redis, beside the windows it is derived from
 * ({@code det:{tenant}:{service}:{metric}}). Both operations are one round
 * trip regardless of series count, so a tick costs a multi-get and a pipelined
 * write.
 *
 * <p>State is derived data with a durable source (Kafka → windows), so Redis
 * losing it costs at most one FOR window of detection delay, never an
 * incident. Idle series expire on their own, which is what bounds the
 * keyspace.
 */
@Component
class RedisSeriesStateStore implements SeriesStateStore {

    private static final Logger log = LoggerFactory.getLogger(RedisSeriesStateStore.class);
    private static final String PREFIX = "det:";
    private static final int FIELDS = 4;

    private final StringRedisTemplate redis;
    private final Duration ttl;

    RedisSeriesStateStore(
            StringRedisTemplate redis, @Value("${traya.detection.state-ttl-ms:7200000}") long stateTtlMillis) {
        if (stateTtlMillis <= 0) {
            throw new IllegalArgumentException("traya.detection.state-ttl-ms must be > 0, got " + stateTtlMillis);
        }
        this.redis = redis;
        this.ttl = Duration.ofMillis(stateTtlMillis);
    }

    @Override
    public Map<String, SeriesState.Snapshot> load(Collection<String> seriesKeys) {
        if (seriesKeys.isEmpty()) {
            return Map.of();
        }
        List<String> ordered = seriesKeys.stream().map(key -> PREFIX + key).toList();
        List<String> values = redis.opsForValue().multiGet(ordered);
        if (values == null) {
            return Map.of();
        }
        Map<String, SeriesState.Snapshot> snapshots = new HashMap<>();
        int index = 0;
        for (String seriesKey : seriesKeys) {
            String encoded = index < values.size() ? values.get(index) : null;
            index++;
            SeriesState.Snapshot snapshot = decode(encoded);
            if (snapshot != null) {
                snapshots.put(seriesKey, snapshot);
            }
        }
        return snapshots;
    }

    @Override
    public void save(Map<String, SeriesState.Snapshot> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        Map<String, String> encoded = new LinkedHashMap<>();
        snapshots.forEach((seriesKey, snapshot) -> encoded.put(PREFIX + seriesKey, encode(snapshot)));
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> Object execute(RedisOperations<K, V> operations) {
                RedisOperations<String, String> strings = (RedisOperations<String, String>) operations;
                encoded.forEach((key, value) -> strings.opsForValue().set(key, value, ttl));
                return null;
            }
        });
    }

    private static String encode(SeriesState.Snapshot snapshot) {
        return snapshot.phase().name()
                + ':'
                + snapshot.firstBreachMillis()
                + ':'
                + snapshot.ewmaFast()
                + ':'
                + snapshot.ewmaSlow();
    }

    /** Unreadable state restarts the series rather than failing the tick. */
    private static SeriesState.Snapshot decode(String encoded) {
        if (encoded == null) {
            return null;
        }
        String[] parts = encoded.split(":", FIELDS);
        if (parts.length != FIELDS) {
            log.warn("discarding malformed detector state: {}", encoded);
            return null;
        }
        try {
            return new SeriesState.Snapshot(
                    SeriesState.Phase.valueOf(parts[0]),
                    Long.parseLong(parts[1]),
                    Double.parseDouble(parts[2]),
                    Double.parseDouble(parts[3]));
        } catch (IllegalArgumentException malformed) {
            log.warn("discarding malformed detector state: {}", encoded);
            return null;
        }
    }
}
