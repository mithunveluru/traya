package com.traya.streamprocessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.traya.telemetry.DetectorWindows;
import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisZSetCommands.ZAddArgs;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Runs the writer against in-memory hashes and sorted sets so the stored window can be inspected. */
class DetectorWindowRetentionTest {

    private static final long T0 = 1_700_000_000_000L;
    // DetectionLoop compares the last 90 s with the 15 min before it
    private static final Duration DETECTOR_HISTORY = Duration.ofSeconds(15 * 60 + 90);

    private static Signal sample(long tsMillis, double value, Map<String, String> attributes) {
        return Signal.builder()
                .tenantId("t1")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("http.server.duration")
                .timestampUnixNano(tsMillis * 1_000_000)
                .value(value)
                .attributes(attributes)
                .build();
    }

    /** What one or more batches leave behind: series to its {@code tsNanos:sample} entries, newest first. */
    @SafeVarargs
    private static Map<String, List<String>> stored(List<Signal>... batches) {
        var redis = new FakeRedis();
        var writer = new DetectorWindowWriter(redis.template, new SimpleMeterRegistry());
        for (List<Signal> batch : batches) {
            writer.record(batch);
        }
        return redis.series();
    }

    /** Hashes and sorted sets, as far as the writer uses them. */
    private static final class FakeRedis {
        private final Map<String, Map<String, String>> hashes = new HashMap<>();
        private final Map<String, Map<String, Double>> sortedSets = new HashMap<>();
        private final List<Object> replies = new ArrayList<>();
        private final StringRedisTemplate template = mock(StringRedisTemplate.class);

        FakeRedis() {
            RedisConnection connection = mock(RedisConnection.class, RETURNS_DEEP_STUBS);
            var hash = connection.hashCommands();
            doAnswer(call -> {
                        call.<Map<byte[], byte[]>>getArgument(1).forEach((field, value) -> hashes.computeIfAbsent(
                                        text(call.getArgument(0)), k -> new HashMap<>())
                                .put(text(field), text(value)));
                        return null;
                    })
                    .when(hash)
                    .hMSet(any(byte[].class), anyMap());
            var sorted = connection.zSetCommands();
            doAnswer(call -> {
                        sortedSets
                                .computeIfAbsent(text(call.getArgument(0)), k -> new HashMap<>())
                                .merge(text(call.getArgument(2)), call.getArgument(1), Math::max);
                        return null;
                    })
                    .when(sorted)
                    .zAdd(any(byte[].class), anyDouble(), any(byte[].class), any(ZAddArgs.class));
            doAnswer(call -> {
                        double max = call.getArgument(2);
                        set(call.getArgument(0)).values().removeIf(score -> score <= max);
                        replies.add(0L);
                        return null;
                    })
                    .when(sorted)
                    .zRemRangeByScore(any(byte[].class), anyDouble(), anyDouble());
            doAnswer(call -> {
                        replies.add((long) set(call.getArgument(0)).size());
                        return null;
                    })
                    .when(sorted)
                    .zCard(any(byte[].class));
            doAnswer(call -> {
                        replies.add(set(call.getArgument(0)).get(text(call.getArgument(1))));
                        return null;
                    })
                    .when(sorted)
                    .zScore(any(byte[].class), any(byte[].class));
            when(template.executePipelined(any(RedisCallback.class))).thenAnswer(call -> {
                replies.clear();
                call.<RedisCallback<?>>getArgument(0).doInRedis(connection);
                return new ArrayList<>(replies);
            });
        }

        private Map<String, Double> set(byte[] key) {
            return sortedSets.getOrDefault(text(key), new HashMap<>());
        }

        /** The two-minute chunks of a series put back together. */
        Map<String, List<String>> series() {
            Map<String, List<String>> series = new TreeMap<>();
            hashes.forEach((key, samples) -> samples.forEach((ts, sample) -> series.computeIfAbsent(
                            key.substring(0, key.lastIndexOf(':')), k -> new ArrayList<>())
                    .add(ts + ":" + sample)));
            series.values().forEach(entries -> entries.sort(Comparator.reverseOrder()));
            return series;
        }
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Test
    void theWindowStoreRemembersWhichRouteWasSlow() {
        Map<String, String> pay = Map.of("http.route", "/pay");
        Map<String, String> health = Map.of("http.route", "/health");

        var paySlow = stored(List.of(sample(T0, 900, pay), sample(T0 + 1, 5, health)));
        var healthSlow = stored(List.of(sample(T0, 900, health), sample(T0 + 1, 5, pay)));

        assertThat(paySlow).isNotEmpty().isNotEqualTo(healthSlow);
    }

    @Test
    void aBusySeriesKeepsTheHistoryTheDetectorComparesAgainst() {
        List<Signal> tenPerSecondForTwentyMinutes = LongStream.range(0, 20 * 60 * 10)
                .mapToObj(i -> sample(T0 + i * 100, 50, Map.of()))
                .toList();

        List<Long> kept = stored(tenPerSecondForTwentyMinutes).values().iterator().next().stream()
                .map(entry -> Long.parseLong(entry.substring(0, entry.indexOf(':'))) / 1_000_000)
                .toList();

        assertThat(Duration.ofMillis(kept.get(0) - kept.get(kept.size() - 1)))
                .as("history kept in %d samples", kept.size())
                .isGreaterThanOrEqualTo(DETECTOR_HISTORY);
    }

    @Test
    void aRedeliveredBatchLeavesTheWindowAsItWas() {
        List<Signal> batch = List.of(sample(T0, 50, Map.of()), sample(T0 + 1000, 60, Map.of()));

        assertThat(stored(batch, batch)).isNotEmpty().isEqualTo(stored(batch));
    }

    @Test
    void anOlderBatchDoesNotMakeAFreshSeriesLookFinished() {
        var redis = new FakeRedis();
        var writer = new DetectorWindowWriter(redis.template, new SimpleMeterRegistry());

        writer.record(List.of(sample(T0 + 60_000, 50, Map.of())));
        writer.record(List.of(sample(T0, 50, Map.of())));

        assertThat(redis.sortedSets.get("wins:t1:checkout")).containsEntry("http.server.duration", T0 + 60_000.0);
        assertThat(redis.sortedSets.get("wins")).containsEntry("t1:checkout", T0 + 60_000.0);
    }

    @Test
    void seriesPastTheCapAreDroppedAndCountedWhileKnownOnesGoOn() {
        var redis = new FakeRedis();
        var meters = new SimpleMeterRegistry();
        var writer = new DetectorWindowWriter(redis.template, meters);
        int max = DetectorWindowWriter.MAX_SERIES_PER_SERVICE;
        writer.record(IntStream.range(0, max)
                .mapToObj(i -> sample(T0, 50, Map.of("user", "u" + i)))
                .toList());

        writer.record(
                List.of(sample(T0 + 1000, 50, Map.of("user", "new")), sample(T0 + 1000, 50, Map.of("user", "u0"))));

        assertThat(redis.series())
                .hasSize(max)
                .hasEntrySatisfying("win:t1:checkout:http.server.duration{user=u0}", entries -> assertThat(entries)
                        .hasSize(2));
        assertThat(meters.get("traya_processor_window_samples_dropped_total")
                        .counter()
                        .count())
                .isEqualTo(1);

        // the others stopped reporting, which frees their places
        long later = T0 + DetectorWindows.RETENTION.toMillis() + 2000;
        writer.record(List.of(sample(later, 50, Map.of("user", "new"))));
        assertThat(redis.series()).containsKey("win:t1:checkout:http.server.duration{user=new}");
    }
}
