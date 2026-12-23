package com.traya.intelligence.correlation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import com.traya.telemetry.WindowSample;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisHashCommands;
import org.springframework.data.redis.connection.RedisZSetCommands;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;

/** The windows DetectorWindowWriter leaves in Redis, held in memory. */
public final class InMemoryDetectorWindows {

    private final Map<String, Map<String, String>> hashes = new HashMap<>();
    private final Map<String, Map<String, Long>> indexes = new HashMap<>();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final List<Object> replies = new ArrayList<>();
    private int chunksRead;

    @SuppressWarnings("unchecked")
    public InMemoryDetectorWindows() {
        ZSetOperations<String, String> sortedSets = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(sortedSets);
        when(sortedSets.rangeByScore(anyString(), anyDouble(), anyDouble()))
                .thenAnswer(
                        call -> since(call.getArgument(0), call.getArgument(1)).keySet());

        RedisZSetCommands sortedSetCommands = mock(RedisZSetCommands.class);
        when(sortedSetCommands.zRangeByScoreWithScores(any(byte[].class), anyDouble(), anyDouble()))
                .thenAnswer(call -> {
                    Set<TypedTuple<String>> found = new LinkedHashSet<>();
                    since(text(call.getArgument(0)), call.getArgument(1))
                            .forEach((member, score) -> found.add(new DefaultTypedTuple<>(member, (double) score)));
                    replies.add(found);
                    return null;
                });
        RedisHashCommands hashCommands = mock(RedisHashCommands.class);
        when(hashCommands.hGetAll(any(byte[].class))).thenAnswer(call -> {
            chunksRead++;
            replies.add(Map.copyOf(hashes.getOrDefault(text(call.getArgument(0)), Map.of())));
            return null;
        });
        when(hashCommands.hLen(any(byte[].class))).thenAnswer(call -> {
            replies.add((long)
                    hashes.getOrDefault(text(call.getArgument(0)), Map.of()).size());
            return null;
        });
        RedisConnection connection = mock(RedisConnection.class);
        when(connection.zSetCommands()).thenReturn(sortedSetCommands);
        when(connection.hashCommands()).thenReturn(hashCommands);
        when(redis.executePipelined(any(RedisCallback.class))).thenAnswer(call -> {
            replies.clear();
            call.<RedisCallback<?>>getArgument(0).doInRedis(connection);
            return List.copyOf(replies);
        });
    }

    private Map<String, Long> since(String key, double from) {
        Map<String, Long> found = new TreeMap<>(indexes.getOrDefault(key, Map.of()));
        found.values().removeIf(newest -> newest < from);
        return found;
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public void add(String tenantId, String service, String metric, long tsMillis, double value) {
        add(Signal.builder()
                .tenantId(tenantId)
                .serviceName(service)
                .type(SignalType.METRIC)
                .name(metric)
                .timestampUnixNano(tsMillis * 1_000_000)
                .value(value)
                .build());
    }

    public void add(Signal s) {
        if (!DetectorWindows.isWatched(s)) {
            return;
        }
        long millis = s.timestampUnixNano() / 1_000_000;
        String series = DetectorWindows.series(s);
        hashes.computeIfAbsent(
                        DetectorWindows.chunkKey(s.tenantId(), s.serviceName(), series, DetectorWindows.chunk(millis)),
                        k -> new HashMap<>())
                .put(Long.toString(s.timestampUnixNano()), WindowSample.encode(s));
        indexes.computeIfAbsent(DetectorWindows.seriesKey(s.tenantId(), s.serviceName()), k -> new HashMap<>())
                .merge(series, millis, Math::max);
        indexes.computeIfAbsent(DetectorWindows.SERVICES_KEY, k -> new HashMap<>())
                .merge(DetectorWindows.serviceMember(s.tenantId(), s.serviceName()), millis, Math::max);
    }

    public StringRedisTemplate redis() {
        return redis;
    }

    /** How many chunks were read in full, not just asked for their size. */
    public int chunksRead() {
        return chunksRead;
    }

    public SeriesStatsSource stats() {
        return new RedisSeriesStatsSource(redis);
    }
}
