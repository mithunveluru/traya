package com.traya.intelligence.correlation;

import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.WindowSample;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.springframework.data.redis.connection.RedisHashCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Reads window chunks, keeping the ones it has seen. A kept one is taken as current as long as its size in Redis is the
 * same: samples are only added, or written again when Kafka redelivers them. Two senders that share a series and a
 * nanosecond do overwrite each other unnoticed, but then neither value is more right than the other. Nine in ten chunks
 * of a detection tick were already read by the last one.
 */
final class DetectorWindowReader {

    /** Past it the chunks unused for longest are dropped, and read again when needed. */
    private static final long MAX_KEPT_BYTES = 200_000_000;

    /** Levels, which are nearly all samples, are kept as plain numbers; {@code points} is null for them. */
    private record Chunk(long number, long bytes, int size, long[] millis, double[] levels, List<WindowSample> points) {

        /** What a chunk costs without its samples and the text of its key: the map entry, the key and the arrays. */
        private static final int OVERHEAD_BYTES = 200;

        static Chunk of(String key, Map<String, String> entries) {
            long number = Long.parseLong(key.substring(key.lastIndexOf(':') + 1));
            long bytes = OVERHEAD_BYTES + key.length();
            List<WindowSample> points = new ArrayList<>(entries.size());
            entries.forEach((ts, sample) -> points.add(WindowSample.decode(Long.parseLong(ts), sample)));
            points.sort(Comparator.comparingLong(WindowSample::millis));
            if (points.stream().anyMatch(p -> p.temporality() != null)) {
                bytes += points.stream().mapToLong(Chunk::bytes).sum();
                return new Chunk(number, bytes, points.size(), null, null, points);
            }
            return new Chunk(
                    number,
                    bytes + 16L * points.size(),
                    points.size(),
                    points.stream().mapToLong(WindowSample::millis).toArray(),
                    points.stream().mapToDouble(WindowSample::value).toArray(),
                    null);
        }

        /** The object and its place in the list, and for a histogram two arrays with 8 bytes a bucket each. */
        private static long bytes(WindowSample point) {
            return 52
                    + (point.histogram() == null
                            ? 0
                            : 64 + 16L * point.histogram().bounds().length);
        }

        void addTo(List<WindowSample> samples) {
            if (points != null) {
                samples.addAll(points);
                return;
            }
            for (int i = 0; i < size; i++) {
                samples.add(new WindowSample(millis[i], levels[i], null, 0, null));
            }
        }
    }

    private final StringRedisTemplate redis;
    private final Map<String, Chunk> kept = new LinkedHashMap<>(16, 0.75f, true);
    private final long maxKeptBytes;
    private long keptBytes;
    private long oldestReachable = Long.MIN_VALUE;

    DetectorWindowReader(StringRedisTemplate redis) {
        this(redis, MAX_KEPT_BYTES);
    }

    DetectorWindowReader(StringRedisTemplate redis, long maxKeptBytes) {
        this.redis = redis;
        this.maxKeptBytes = maxKeptBytes;
    }

    /**
     * The samples of each window, given as its chunk keys in time order. {@code onsetMillis} is where the windows are
     * split; what is kept ages by it and not by the samples, whose senders' clocks may run ahead.
     */
    List<List<WindowSample>> read(List<List<String>> windows, long onsetMillis) {
        List<String> keys = windows.stream().flatMap(List::stream).toList();
        List<Object> sizes = pipelined(keys, RedisHashCommands::hLen);
        Chunk[] chunks = new Chunk[keys.size()];
        List<String> changed = new ArrayList<>();
        synchronized (kept) {
            dropExpired(onsetMillis);
            for (int i = 0; i < chunks.length; i++) {
                long size = (Long) sizes.get(i);
                Chunk chunk = size == 0 ? null : kept.get(keys.get(i));
                if (chunk != null && chunk.size() == size) {
                    chunks[i] = chunk;
                } else if (size > 0) {
                    changed.add(keys.get(i));
                }
            }
        }
        List<Object> contents = pipelined(changed, RedisHashCommands::hGetAll);
        for (int i = 0, fetched = 0; fetched < changed.size(); i++) {
            if (keys.get(i).equals(changed.get(fetched))) {
                @SuppressWarnings("unchecked")
                Map<String, String> entries = (Map<String, String>) contents.get(fetched++);
                chunks[i] = Chunk.of(keys.get(i), entries);
                keep(keys.get(i), chunks[i]);
            }
        }
        List<List<WindowSample>> samples = new ArrayList<>();
        int next = 0;
        for (List<String> window : windows) {
            List<WindowSample> ofWindow = new ArrayList<>();
            for (int i = 0; i < window.size(); i++) {
                Chunk chunk = chunks[next++];
                if (chunk != null) {
                    chunk.addTo(ofWindow);
                }
            }
            samples.add(ofWindow);
        }
        return samples;
    }

    /** No read reaches these any more, and Redis lets go of them at about the same time. */
    private void dropExpired(long onsetMillis) {
        long oldest = DetectorWindows.chunk(onsetMillis - DetectorWindows.RETENTION.toMillis());
        if (oldest <= oldestReachable) {
            return;
        }
        oldestReachable = oldest;
        kept.values().removeIf(chunk -> {
            boolean expired = chunk.number() < oldest;
            keptBytes -= expired ? chunk.bytes() : 0;
            return expired;
        });
    }

    private void keep(String key, Chunk chunk) {
        synchronized (kept) {
            if (chunk.number() < oldestReachable) {
                return;
            }
            Chunk replaced = kept.put(key, chunk);
            keptBytes += chunk.bytes() - (replaced == null ? 0 : replaced.bytes());
            var oldest = kept.entrySet().iterator();
            while (keptBytes > maxKeptBytes) {
                keptBytes -= oldest.next().getValue().bytes();
                oldest.remove();
            }
        }
    }

    int keptChunks() {
        synchronized (kept) {
            return kept.size();
        }
    }

    long keptBytes() {
        synchronized (kept) {
            return keptBytes;
        }
    }

    private List<Object> pipelined(List<String> keys, BiConsumer<RedisHashCommands, byte[]> command) {
        return redis.executePipelined((RedisCallback<Object>) connection -> {
            keys.forEach(key -> command.accept(connection.hashCommands(), key.getBytes(StandardCharsets.UTF_8)));
            return null;
        });
    }
}
