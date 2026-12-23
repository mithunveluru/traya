package com.traya.streamprocessor;

import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.Signal;
import com.traya.telemetry.WindowSample;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisZSetCommands.ZAddArgs;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Raw samples of every series in Redis for the detection engine's
 * median+MAD baselines, laid out as {@link DetectorWindows} describes.
 * Best-effort: this is derived hot state, rebuildable by replaying Kafka,
 * so a Redis hiccup must never stall ingestion.
 */
@Component
class DetectorWindowWriter {

    /**
     * Above what a service normally reports, and low enough that an attribute with unbounded values cannot fill Redis
     * or slow detection down. Series past it are dropped and counted: folding them together would mix unrelated values,
     * which is what telling series apart is meant to end.
     */
    static final int MAX_SERIES_PER_SERVICE = 500;

    private static final long TTL_SECONDS = DetectorWindows.RETENTION.toSeconds() + DetectorWindows.CHUNK_MILLIS / 1000;

    private static final Logger log = LoggerFactory.getLogger(DetectorWindowWriter.class);

    private record Service(String tenantId, String name) {}

    private final StringRedisTemplate redis;
    private final Counter failures;
    private final Counter dropped;
    private final Set<Service> warned = ConcurrentHashMap.newKeySet();

    DetectorWindowWriter(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.failures =
                Counter.builder("traya_processor_window_write_failures_total").register(meterRegistry);
        this.dropped =
                Counter.builder("traya_processor_window_samples_dropped_total").register(meterRegistry);
    }

    void record(List<Signal> signals) {
        Map<Service, Map<String, List<Signal>>> services = new LinkedHashMap<>();
        for (Signal s : signals) {
            if (DetectorWindows.isWatched(s)) {
                services.computeIfAbsent(new Service(s.tenantId(), s.serviceName()), k -> new LinkedHashMap<>())
                        .computeIfAbsent(DetectorWindows.series(s), k -> new ArrayList<>())
                        .add(s);
            }
        }
        if (services.isEmpty()) {
            return;
        }
        try {
            dropPastCap(services);
            redis.executePipelined((RedisCallback<Object>) connection -> {
                services.forEach((service, series) -> write(connection, service, series));
                return null;
            });
        } catch (RuntimeException e) {
            failures.increment();
            log.warn("detector window update failed, windows rebuild from replay", e);
        }
    }

    private void dropPastCap(Map<Service, Map<String, List<Signal>>> services) {
        List<Object> replies = redis.executePipelined((RedisCallback<Object>) connection -> {
            var commands = connection.zSetCommands();
            services.forEach((service, series) -> {
                byte[] index = bytes(DetectorWindows.seriesKey(service.tenantId(), service.name()));
                long newest = series.values().stream()
                        .mapToLong(DetectorWindowWriter::newestMillis)
                        .max()
                        .orElseThrow();
                // a sender whose clock runs ahead must not make every other series look finished
                long now = Math.min(newest, System.currentTimeMillis());
                long expired = now - DetectorWindows.RETENTION.toMillis();
                commands.zRemRangeByScore(bytes(DetectorWindows.SERVICES_KEY), 0, expired);
                commands.zRemRangeByScore(index, 0, expired);
                commands.zCard(index);
                series.keySet().forEach(id -> commands.zScore(index, bytes(id)));
            });
            return null;
        });
        int reply = 0;
        for (var entry : services.entrySet()) {
            long known = (Long) replies.get(reply + 2);
            reply += 3;
            for (var series = entry.getValue().entrySet().iterator(); series.hasNext(); ) {
                List<Signal> samples = series.next().getValue();
                if (replies.get(reply++) != null || known++ < MAX_SERIES_PER_SERVICE) {
                    continue;
                }
                series.remove();
                dropped.increment(samples.size());
                if (warned.add(entry.getKey())) {
                    log.warn(
                            "{} of tenant {} reports more than {} series, the rest are not watched",
                            entry.getKey().name(),
                            entry.getKey().tenantId(),
                            MAX_SERIES_PER_SERVICE);
                }
            }
        }
    }

    private static void write(RedisConnection connection, Service service, Map<String, List<Signal>> series) {
        byte[] index = bytes(DetectorWindows.seriesKey(service.tenantId(), service.name()));
        long newest = 0;
        for (var entry : series.entrySet()) {
            Map<Long, Map<byte[], byte[]>> chunks = new HashMap<>();
            for (Signal s : entry.getValue()) {
                chunks.computeIfAbsent(DetectorWindows.chunk(millis(s)), k -> new LinkedHashMap<>())
                        .put(bytes(Long.toString(s.timestampUnixNano())), bytes(WindowSample.encode(s)));
            }
            chunks.forEach((chunk, samples) -> {
                byte[] key = bytes(DetectorWindows.chunkKey(service.tenantId(), service.name(), entry.getKey(), chunk));
                connection.hashCommands().hMSet(key, samples);
                connection.keyCommands().expire(key, TTL_SECONDS);
            });
            long newestOfSeries = newestMillis(entry.getValue());
            newest = Math.max(newest, newestOfSeries);
            index(connection, index, newestOfSeries, entry.getKey());
        }
        if (newest > 0) {
            index(
                    connection,
                    bytes(DetectorWindows.SERVICES_KEY),
                    newest,
                    DetectorWindows.serviceMember(service.tenantId(), service.name()));
        }
    }

    private static void index(RedisConnection connection, byte[] key, long newestMillis, String member) {
        // greater only: a replayed batch must not turn the time back
        connection
                .zSetCommands()
                .zAdd(key, newestMillis, bytes(member), ZAddArgs.empty().gt());
        connection.keyCommands().expire(key, TTL_SECONDS);
    }

    private static long newestMillis(List<Signal> samples) {
        return samples.stream().mapToLong(DetectorWindowWriter::millis).max().orElseThrow();
    }

    private static long millis(Signal s) {
        return s.timestampUnixNano() / 1_000_000;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
