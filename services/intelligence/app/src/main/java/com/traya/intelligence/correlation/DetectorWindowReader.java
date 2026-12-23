package com.traya.intelligence.correlation;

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
 * Reads window chunks, keeping the ones it has seen. Samples are only ever added to a chunk, so a kept one is current
 * as long as its size in Redis is the same. Nine in ten chunks of a detection tick were already read by the last one.
 */
final class DetectorWindowReader {

    /** 16 bytes each. Past it the chunks unused for longest are read again when needed. */
    private static final int MAX_KEPT_SAMPLES = 10_000_000;

    /** Levels, which are nearly all samples, are kept as plain numbers; {@code points} is null for them. */
    private record Chunk(int size, long[] millis, double[] levels, List<WindowSample> points) {

        static Chunk of(Map<String, String> entries) {
            List<WindowSample> points = new ArrayList<>(entries.size());
            entries.forEach((ts, sample) -> points.add(WindowSample.decode(Long.parseLong(ts), sample)));
            points.sort(Comparator.comparingLong(WindowSample::millis));
            if (points.stream().anyMatch(p -> p.temporality() != null)) {
                return new Chunk(points.size(), null, null, points);
            }
            return new Chunk(
                    points.size(),
                    points.stream().mapToLong(WindowSample::millis).toArray(),
                    points.stream().mapToDouble(WindowSample::value).toArray(),
                    null);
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
    private int keptSamples;

    DetectorWindowReader(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** The samples of each window, given as its chunk keys in time order. */
    List<List<WindowSample>> read(List<List<String>> windows) {
        List<String> keys = windows.stream().flatMap(List::stream).toList();
        List<Object> sizes = pipelined(keys, RedisHashCommands::hLen);
        Chunk[] chunks = new Chunk[keys.size()];
        List<String> changed = new ArrayList<>();
        synchronized (kept) {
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
                chunks[i] = Chunk.of(entries);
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

    private void keep(String key, Chunk chunk) {
        synchronized (kept) {
            Chunk replaced = kept.put(key, chunk);
            keptSamples += chunk.size() - (replaced == null ? 0 : replaced.size());
            var oldest = kept.entrySet().iterator();
            while (keptSamples > MAX_KEPT_SAMPLES) {
                keptSamples -= oldest.next().getValue().size();
                oldest.remove();
            }
        }
    }

    private List<Object> pipelined(List<String> keys, BiConsumer<RedisHashCommands, byte[]> command) {
        return redis.executePipelined((RedisCallback<Object>) connection -> {
            keys.forEach(key -> command.accept(connection.hashCommands(), key.getBytes(StandardCharsets.UTF_8)));
            return null;
        });
    }
}
