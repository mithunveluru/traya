package com.traya.intelligence.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Election, exclusivity and failover against a real Postgres. Replicas are
 * separate {@link SchedulerLease} instances holding their own sessions, which
 * is the only thing that distinguishes them in production.
 */
@Testcontainers
class SchedulerLeaseIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    private static final long LOCK_KEY = 990_001;

    private final List<SchedulerLease> leases = new ArrayList<>();

    private SchedulerLease replica() {
        return replica(LOCK_KEY);
    }

    private SchedulerLease replica(long lockKey) {
        SchedulerLease lease = new SchedulerLease(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword(),
                lockKey,
                5_000,
                10_000,
                new SimpleMeterRegistry());
        leases.add(lease);
        return lease;
    }

    @AfterEach
    void releaseAll() {
        leases.forEach(SchedulerLease::close);
        leases.clear();
    }

    @Test
    void exactlyOneReplicaWinsWhenAllContendAtOnce() throws Exception {
        int replicas = 8;
        List<SchedulerLease> contenders = new ArrayList<>();
        for (int i = 0; i < replicas; i++) {
            contenders.add(replica());
        }
        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(replicas);
        try (ExecutorService pool = Executors.newFixedThreadPool(replicas)) {
            for (SchedulerLease contender : contenders) {
                pool.submit(() -> {
                    try {
                        startLine.await();
                        contender.heartbeat();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startLine.countDown();
            assertThat(finished.await(30, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(contenders.stream().filter(SchedulerLease::isLeader).count()).isEqualTo(1);
    }

    @Test
    void aFollowerIsPromotedWhenTheLeaderStopsGracefully() {
        SchedulerLease first = replica();
        SchedulerLease second = replica();

        first.heartbeat();
        second.heartbeat();

        assertThat(first.isLeader()).isTrue();
        assertThat(second.isLeader()).isFalse();

        first.close();
        second.heartbeat();

        assertThat(second.isLeader()).isTrue();
        assertThat(first.isLeader()).isFalse();
    }

    @Test
    void aLeaderThatLosesItsSessionDemotesItselfAndTheLockIsFreed() throws Exception {
        SchedulerLease leader = replica();
        SchedulerLease follower = replica();
        leader.heartbeat();
        assertThat(leader.isLeader()).isTrue();

        terminateLockSessions();

        assertThat(leader.isLeader()).isFalse();
        follower.heartbeat();
        assertThat(follower.isLeader()).isTrue();
    }

    @Test
    void repeatedHeartbeatsDoNotReacquireOrStackLocks() {
        SchedulerLease leader = replica();
        for (int i = 0; i < 5; i++) {
            leader.heartbeat();
        }
        assertThat(leader.isLeader()).isTrue();

        // one unlock must be enough, a stacked lock would still be held
        leader.close();

        SchedulerLease follower = replica();
        follower.heartbeat();
        assertThat(follower.isLeader()).isTrue();
    }

    @Test
    void differentLockKeysElectIndependentLeaders() {
        SchedulerLease detection = replica(LOCK_KEY);
        SchedulerLease other = replica(LOCK_KEY + 1);

        detection.heartbeat();
        other.heartbeat();

        assertThat(detection.isLeader()).isTrue();
        assertThat(other.isLeader()).isTrue();
    }

    @Test
    void closingIsIdempotentForAReplicaThatNeverLed() {
        SchedulerLease leader = replica();
        SchedulerLease follower = replica();
        leader.heartbeat();
        follower.heartbeat();

        follower.close();
        follower.close();

        assertThat(leader.isLeader()).isTrue();
    }

    @Test
    void invalidConfigurationFailsFast() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        assertThatThrownBy(() -> new SchedulerLease("", "u", "p", 1, 5_000, 10_000, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("spring.datasource.url");
        assertThatThrownBy(() -> new SchedulerLease("jdbc:postgresql://h/d", "u", "p", 1, 0, 10_000, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lease-interval-ms");
        assertThatThrownBy(() -> new SchedulerLease("jdbc:postgresql://h/d", "u", "p", 1, 5_000, -1, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("socket-timeout-ms");
    }

    /** Failure injection: drop the lock holder's backend the way a network partition would. */
    private void terminateLockSessions() throws Exception {
        try (Connection admin = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = admin.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE application_name = 'traya-intelligence-scheduler' AND pid <> pg_backend_pid()");
        }
    }
}
