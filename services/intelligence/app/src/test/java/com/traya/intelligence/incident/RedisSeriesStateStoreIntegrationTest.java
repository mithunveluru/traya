package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.traya.intelligence.detection.SeriesState;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Detector state round-trips through Redis and expires on its own. */
@Testcontainers
class RedisSeriesStateStoreIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void connect() {
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    private RedisSeriesStateStore store(long ttlMillis) {
        return new RedisSeriesStateStore(redis, ttlMillis);
    }

    @Test
    void snapshotsRoundTripForEveryPhase() {
        RedisSeriesStateStore store = store(60_000);
        Map<String, SeriesState.Snapshot> written = Map.of(
                "t:svc:normal", new SeriesState.Snapshot(SeriesState.Phase.NORMAL, 0, 0, 0),
                "t:svc:suspected", new SeriesState.Snapshot(SeriesState.Phase.SUSPECTED, 1_737_045_600_000L, 1.5, 0.5),
                "t:svc:firing", new SeriesState.Snapshot(SeriesState.Phase.FIRING, 42, -3.25, 17.125));

        store.save(written);

        assertThat(store.load(written.keySet())).isEqualTo(written);
    }

    @Test
    void missingKeysAreOmittedRatherThanInvented() {
        RedisSeriesStateStore store = store(60_000);
        store.save(Map.of("t:svc:present", new SeriesState.Snapshot(SeriesState.Phase.FIRING, 7, 1, 2)));

        Map<String, SeriesState.Snapshot> loaded = store.load(List.of("t:svc:absent", "t:svc:present"));

        assertThat(loaded).containsOnlyKeys("t:svc:present");
    }

    @Test
    void idleSeriesExpireSoTheKeyspaceStaysBounded() {
        RedisSeriesStateStore store = store(1_000);
        store.save(Map.of("t:svc:idle", new SeriesState.Snapshot(SeriesState.Phase.SUSPECTED, 1, 1, 1)));

        assertThat(redis.getExpire("det:t:svc:idle", TimeUnit.MILLISECONDS)).isPositive();

        redis.delete("det:t:svc:idle");
        assertThat(store.load(List.of("t:svc:idle"))).isEmpty();
    }

    @Test
    void savingRefreshesTheExpiryOfAnActiveSeries() throws Exception {
        RedisSeriesStateStore store = store(2_000);
        SeriesState.Snapshot snapshot = new SeriesState.Snapshot(SeriesState.Phase.FIRING, 1, 1, 1);
        store.save(Map.of("t:svc:active", snapshot));
        Thread.sleep(1_000);
        store.save(Map.of("t:svc:active", snapshot));

        assertThat(redis.getExpire("det:t:svc:active", TimeUnit.MILLISECONDS)).isGreaterThan(1_000);
    }

    @Test
    void corruptStateIsDiscardedInsteadOfFailingTheTick() {
        RedisSeriesStateStore store = store(60_000);
        redis.opsForValue().set("det:t:svc:corrupt", "not-a-snapshot");
        redis.opsForValue().set("det:t:svc:halfwritten", "FIRING:1:2");
        redis.opsForValue().set("det:t:svc:badphase", "MELTING:1:2:3");

        assertThat(store.load(List.of("t:svc:corrupt", "t:svc:halfwritten", "t:svc:badphase")))
                .isEmpty();
    }

    @Test
    void emptyBatchesAreNoOps() {
        RedisSeriesStateStore store = store(60_000);

        store.save(Map.of());

        assertThat(store.load(List.of())).isEmpty();
    }

    @Test
    void invalidTtlFailsFast() {
        assertThatThrownBy(() -> new RedisSeriesStateStore(redis, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("state-ttl-ms");
    }
}
