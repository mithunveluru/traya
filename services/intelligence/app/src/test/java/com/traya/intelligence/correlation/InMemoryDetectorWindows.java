package com.traya.intelligence.correlation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The windows DetectorWindowWriter leaves in Redis, held in memory. */
public final class InMemoryDetectorWindows {

    private static final int WINDOW_SIZE = 720;

    private final Map<String, LinkedList<String>> lists = new LinkedHashMap<>();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    public InMemoryDetectorWindows() {
        ListOperations<String, String> ops = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(ops);
        when(ops.range(anyString(), anyLong(), anyLong()))
                .thenAnswer(call -> List.copyOf(lists.getOrDefault(call.getArgument(0), new LinkedList<>())));
        when(redis.scan(any(ScanOptions.class))).thenAnswer(call -> {
            String prefix = call.<ScanOptions>getArgument(0).getPattern().replace("*", "");
            return cursor(lists.keySet().stream()
                    .filter(key -> key.startsWith(prefix))
                    .toList()
                    .iterator());
        });
    }

    @SuppressWarnings("unchecked")
    private static Cursor<String> cursor(Iterator<String> keys) {
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenAnswer(call -> keys.hasNext());
        when(cursor.next()).thenAnswer(call -> keys.next());
        doAnswer(call -> {
                    keys.forEachRemaining(call.<Consumer<String>>getArgument(0));
                    return null;
                })
                .when(cursor)
                .forEachRemaining(any());
        return cursor;
    }

    public void add(String tenantId, String service, String metric, long tsMillis, double value) {
        LinkedList<String> list =
                lists.computeIfAbsent("win:" + tenantId + ":" + service + ":" + metric, k -> new LinkedList<>());
        list.addFirst(tsMillis * 1_000_000 + ":" + value);
        if (list.size() > WINDOW_SIZE) {
            list.removeLast();
        }
    }

    public StringRedisTemplate redis() {
        return redis;
    }

    public SeriesStatsSource stats() {
        return new RedisSeriesStatsSource(redis);
    }
}
