package com.traya.intelligence.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.intelligence.correlation.SeriesStatsSource;
import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.detection.RuleSet;
import com.traya.intelligence.detection.SeriesState;
import com.traya.intelligence.detection.SeriesStateStore;
import com.traya.intelligence.registry.ServiceRegistry;
import com.traya.intelligence.scheduler.SchedulerLease;
import com.traya.security.TestMigrations;
import com.traya.security.TokenMint;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Detection under replica movement and store failure, against one Postgres,
 * one Redis and one Kafka. Replica A is the Spring context; replica B is
 * wired by hand with its own lease, which is the only thing that separates
 * replicas in production.
 *
 * <p>Every interval is pushed out of the way so ticks are driven explicitly —
 * the properties under test are ordering and ownership, not timing.
 */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "traya.schema-registry.url=mock://failover",
            "traya.detection.rules=classpath:detection-rules-test.yml",
            "traya.detection.interval-ms=3600000",
            "traya.incident.sweep-interval-ms=3600000",
            "traya.dependency.snapshot-interval-ms=3600000",
            "traya.scheduler.lease-interval-ms=3600000"
        })
class LeaderFailoverIntegrationTest {

    /** The test rules sustain for two seconds, so a tick pair must straddle that. */
    private static final long SUSTAIN_MILLIS = 2_500;

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.8.0"));

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("traya.auth.secret", () -> TokenMint.TEST_SECRET);
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        registry.add("traya.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    SchedulerLease leaseA;

    @Autowired
    DetectionLoop loopA;

    @Autowired
    WindowCatalog catalog;

    @Autowired
    SeriesStatsSource seriesStats;

    @Autowired
    RuleSet rules;

    @Autowired
    IncidentService incidents;

    @Autowired
    SeriesStateStore states;

    @Autowired
    ServiceRegistry registry;

    @Autowired
    DependencyGraph graph;

    @Autowired
    com.traya.intelligence.notify.IncidentOutbox outbox;

    @Autowired
    IncidentTimeline timeline;

    private SchedulerLease leaseB;
    private DetectionLoop loopB;

    @BeforeEach
    void startReplicaB() {
        redis.execute((org.springframework.data.redis.core.RedisCallback<Object>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        leaseB = new SchedulerLease(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword(),
                774_127,
                5_000,
                10_000,
                new SimpleMeterRegistry());
        loopB = new DetectionLoop(catalog, seriesStats, rules, incidents, states, leaseB, new SimpleMeterRegistry());
        leaseA.heartbeat();
        leaseB.heartbeat();
    }

    @AfterEach
    void stopReplicaB() {
        leaseB.close();
        // the context keeps running for the next test, so put its lease back
        leaseA.heartbeat();
    }

    @Test
    void onlyOneReplicaOwnsDetection() {
        assertThat(leaseA.isLeader()).isTrue();
        assertThat(leaseB.isLeader()).isFalse();
    }

    @Test
    void aFollowerTicksWithoutDetectingAnything() throws Exception {
        seedSustainedAnomaly("tnt_follower", "payment", "db.pool.pending", 2.0, 40.0);

        for (int i = 0; i < 4; i++) {
            loopB.tick();
            Thread.sleep(SUSTAIN_MILLIS / 2);
        }

        assertThat(incidentCount("tnt_follower")).isZero();
        assertThat(states.load(List.of("tnt_follower:payment:db.pool.pending"))).isEmpty();
    }

    @Test
    void theLeaderOpensExactlyOneIncidentNoMatterHowOftenBothReplicasTick() throws Exception {
        seedSustainedAnomaly("tnt_once", "payment", "db.pool.pending", 2.0, 40.0);

        for (int i = 0; i < 6; i++) {
            loopA.tick();
            loopB.tick();
            Thread.sleep(SUSTAIN_MILLIS / 2);
        }

        assertThat(incidentCount("tnt_once")).isEqualTo(1);
    }

    @Test
    void concurrentTicksFromBothReplicasStillProduceOneIncident() throws Exception {
        seedSustainedAnomaly("tnt_race", "payment", "db.pool.pending", 2.0, 40.0);
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch done = new CountDownLatch(2);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            pool.submit(ticker(loopA, running, done));
            pool.submit(ticker(loopB, running, done));
            Thread.sleep(SUSTAIN_MILLIS * 3);
            running.set(false);
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(incidentCount("tnt_race")).isEqualTo(1);
    }

    /** The property the whole milestone exists for: a half-finished FOR window survives the handoff. */
    @Test
    void aPendingSustainWindowSurvivesLeaderDeathAndFiresUnderTheNewLeader() throws Exception {
        String tenant = "tnt_handoff";
        String seriesKey = tenant + ":checkout:http.server.duration.p99";
        seedSustainedAnomaly(tenant, "checkout", "http.server.duration.p99", 200.0, 2800.0);

        long firstTickMillis = System.currentTimeMillis();
        loopA.tick();

        // the window is open but unsatisfied: state exists, no incident yet
        assertThat(states.load(List.of(seriesKey)))
                .hasEntrySatisfying(
                        seriesKey, snapshot -> assertThat(snapshot.phase()).isEqualTo(SeriesState.Phase.SUSPECTED));
        assertThat(incidentCount(tenant)).isZero();

        leaseA.close();
        assertThat(leaseA.isLeader()).isFalse();
        loopA.tick();
        assertThat(incidentCount(tenant)).isZero();

        leaseB.heartbeat();
        assertThat(leaseB.isLeader()).isTrue();

        Thread.sleep(SUSTAIN_MILLIS);
        long secondTickMillis = System.currentTimeMillis();
        loopB.tick();

        assertThat(incidentCount(tenant)).isEqualTo(1);
        long onsetMillis = jdbc.queryForObject(
                        "SELECT onset_at FROM incidents WHERE tenant_id = ?", java.sql.Timestamp.class, tenant)
                .getTime();
        // onset is replica A's observation, carried across the handoff
        assertThat(onsetMillis).isBetween(firstTickMillis - 1_000, firstTickMillis + 1_000);
        assertThat(onsetMillis).isLessThan(secondTickMillis - SUSTAIN_MILLIS + 1_000);
    }

    @Test
    void thePromotedReplicaKeepsDetectingBrandNewAnomalies() throws Exception {
        String tenant = "tnt_promoted";
        leaseA.close();
        leaseB.heartbeat();
        assertThat(leaseB.isLeader()).isTrue();

        seedSustainedAnomaly(tenant, "payment", "db.pool.pending", 2.0, 40.0);
        for (int i = 0; i < 4; i++) {
            loopB.tick();
            Thread.sleep(SUSTAIN_MILLIS / 2);
        }

        assertThat(incidentCount(tenant)).isEqualTo(1);
    }

    /** Failure injection: the incident write fails, so the window must not be consumed by it. */
    @Test
    void aBreachThatFailsToPersistKeepsItsWindowAndFiresOnceOnRecovery() throws Exception {
        String tenant = "tnt_flaky";
        String seriesKey = tenant + ":payment:db.pool.pending";
        AtomicInteger remainingFailures = new AtomicInteger(2);
        IncidentService flaky =
                new FlakyIncidentService(jdbc, registry, graph, outbox, timeline, leaseA, remainingFailures);
        DetectionLoop loop =
                new DetectionLoop(catalog, seriesStats, rules, flaky, states, leaseA, new SimpleMeterRegistry());

        seedSustainedAnomaly(tenant, "payment", "db.pool.pending", 2.0, 40.0);
        long firstTickMillis = System.currentTimeMillis();
        loop.tick();
        Thread.sleep(SUSTAIN_MILLIS);

        loop.tick();
        assertThat(remainingFailures.get()).isEqualTo(1);
        assertThat(incidentCount(tenant)).isZero();
        // the failed transition was not banked, so the window is still pending
        assertThat(states.load(List.of(seriesKey)))
                .hasEntrySatisfying(
                        seriesKey, snapshot -> assertThat(snapshot.phase()).isEqualTo(SeriesState.Phase.SUSPECTED));

        loop.tick();
        assertThat(remainingFailures.get()).isZero();
        assertThat(incidentCount(tenant)).isZero();

        loop.tick();
        assertThat(incidentCount(tenant)).isEqualTo(1);
        long onsetMillis = jdbc.queryForObject(
                        "SELECT onset_at FROM incidents WHERE tenant_id = ?", java.sql.Timestamp.class, tenant)
                .getTime();
        assertThat(onsetMillis).isBetween(firstTickMillis - 1_000, firstTickMillis + 1_000);

        loop.tick();
        assertThat(incidentCount(tenant)).isEqualTo(1);
    }

    /** Rejects the first n breaches the way an unreachable Postgres would. */
    private static final class FlakyIncidentService extends IncidentService {

        private final AtomicInteger remainingFailures;

        FlakyIncidentService(
                JdbcTemplate jdbc,
                ServiceRegistry registry,
                DependencyGraph graph,
                com.traya.intelligence.notify.IncidentOutbox outbox,
                IncidentTimeline timeline,
                SchedulerLease lease,
                AtomicInteger remainingFailures) {
            super(jdbc, registry, graph, outbox, timeline, lease, 300_000);
            this.remainingFailures = remainingFailures;
        }

        @Override
        public void handleBreach(
                String tenantId, String service, String metric, double z, long onsetMillis, String reason) {
            if (remainingFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new org.springframework.dao.TransientDataAccessResourceException("postgres unavailable");
            }
            super.handleBreach(tenantId, service, metric, z, onsetMillis, reason);
        }
    }

    private Runnable ticker(DetectionLoop loop, AtomicBoolean running, CountDownLatch done) {
        return () -> {
            try {
                while (running.get()) {
                    loop.tick();
                    Thread.sleep(200);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        };
    }

    private long incidentCount(String tenant) {
        return jdbc.queryForObject("SELECT count(*) FROM incidents WHERE tenant_id = ?", Long.class, tenant);
    }

    /** Steady baseline then a sustained spike inside the detector's recent window. */
    private void seedSustainedAnomaly(String tenant, String service, String metric, double baseline, double spike) {
        long now = System.currentTimeMillis();
        String key = "win:" + tenant + ":" + service + ":" + metric;
        for (int i = 0; i < 40; i++) {
            long tsNanos = (now - 14 * 60_000 + i * 20_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + (baseline + (i % 3) * 0.01));
        }
        for (int i = 0; i < 12; i++) {
            long tsNanos = (now - 80_000 + i * 7_000) * 1_000_000L;
            redis.opsForList().leftPush(key, tsNanos + ":" + spike);
        }
    }
}
