package com.traya.intelligence.scheduler;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Elects the single replica that owns intelligence's scheduled work.
 *
 * <p>The election is a session-scoped Postgres advisory lock. Postgres grants
 * it to exactly one session, so two leaders cannot exist by construction — no
 * lease clock, no fencing token, no split-brain to reason about. When the
 * leader dies its session ends and the lock is released, so a follower is
 * promoted without waiting out a timeout.
 *
 * <p>The lock is held on a connection of its own. A pooled connection would be
 * handed back between statements and take the lock with it.
 *
 * <p>{@link #isLeader()} re-validates that connection on every call rather than
 * trusting a cached flag. The only way to hold the lock and not know it is lost
 * is for the session to have died, and that is exactly what the validation
 * detects — so the guard cannot go stale between the heartbeat and the work.
 */
@Component
public class SchedulerLease implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SchedulerLease.class);
    private static final int VALIDATION_TIMEOUT_SECONDS = 5;

    private final String jdbcUrl;
    private final Properties connectionProperties;
    private final long lockKey;
    private final AtomicInteger leader = new AtomicInteger();
    private final Counter acquisitions;
    private final Counter losses;
    private final Object monitor = new Object();
    private Connection connection;

    public SchedulerLease(
            @Value("${spring.datasource.url}") String jdbcUrl,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password,
            @Value("${traya.scheduler.lock-key:774127}") long lockKey,
            @Value("${traya.scheduler.lease-interval-ms:5000}") long leaseIntervalMillis,
            @Value("${traya.scheduler.socket-timeout-ms:10000}") long socketTimeoutMillis,
            MeterRegistry meterRegistry) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("spring.datasource.url is required for scheduler leader election");
        }
        if (leaseIntervalMillis <= 0) {
            throw new IllegalArgumentException(
                    "traya.scheduler.lease-interval-ms must be > 0, got " + leaseIntervalMillis);
        }
        if (socketTimeoutMillis <= 0) {
            throw new IllegalArgumentException(
                    "traya.scheduler.socket-timeout-ms must be > 0, got " + socketTimeoutMillis);
        }
        this.jdbcUrl = jdbcUrl;
        this.lockKey = lockKey;
        this.connectionProperties = new Properties();
        this.connectionProperties.setProperty("user", username == null ? "" : username);
        this.connectionProperties.setProperty("password", password == null ? "" : password);
        // a black-holed session must fail the guard, not hang it
        this.connectionProperties.setProperty("socketTimeout", Long.toString(Math.max(1, socketTimeoutMillis / 1_000)));
        this.connectionProperties.setProperty("connectTimeout", "5");
        this.connectionProperties.setProperty("ApplicationName", "traya-intelligence-scheduler");
        this.acquisitions =
                Counter.builder("traya_scheduler_leader_acquisitions_total").register(meterRegistry);
        this.losses = Counter.builder("traya_scheduler_leader_losses_total").register(meterRegistry);
        meterRegistry.gauge("traya_scheduler_leader", leader);
    }

    /**
     * Attempts acquisition if this replica is not already the leader.
     *
     * <p>Idempotent, and a no-op for the leader — the lock has no expiry, so
     * there is nothing to renew. Followers keep trying.
     */
    @Scheduled(fixedDelayString = "${traya.scheduler.lease-interval-ms:5000}")
    public void heartbeat() {
        if (!isLeader()) {
            tryAcquire();
        }
    }

    /**
     * Whether this replica currently owns the scheduled work.
     *
     * @return true only while the lock-holding session is confirmed alive
     */
    public boolean isLeader() {
        synchronized (monitor) {
            if (connection == null) {
                return false;
            }
            try (Statement validation = connection.createStatement()) {
                validation.setQueryTimeout(VALIDATION_TIMEOUT_SECONDS);
                validation.execute("SELECT 1");
                return true;
            } catch (SQLException lost) {
                log.warn("scheduler lock session lost, demoting: {}", lost.toString());
                release();
                losses.increment();
                return false;
            }
        }
    }

    private void tryAcquire() {
        synchronized (monitor) {
            if (connection != null) {
                return;
            }
            Connection candidate = null;
            try {
                candidate = DriverManager.getConnection(jdbcUrl, connectionProperties);
                candidate.setAutoCommit(true);
                if (locked(candidate)) {
                    connection = candidate;
                    leader.set(1);
                    acquisitions.increment();
                    log.info("scheduler leadership acquired on lock key {}", lockKey);
                    return;
                }
                candidate.close();
            } catch (SQLException e) {
                closeQuietly(candidate);
                log.warn("scheduler leadership attempt failed: {}", e.toString());
            }
        }
    }

    private boolean locked(Connection candidate) throws SQLException {
        try (PreparedStatement statement = candidate.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            statement.setLong(1, lockKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }

    /** Releases the lock so a follower is promoted immediately on a graceful stop. */
    @Override
    public void close() {
        synchronized (monitor) {
            if (connection == null) {
                return;
            }
            try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                statement.setLong(1, lockKey);
                statement.execute();
            } catch (SQLException e) {
                log.debug("advisory unlock failed, closing the session releases it anyway: {}", e.toString());
            }
            release();
            log.info("scheduler leadership released");
        }
    }

    private void release() {
        closeQuietly(connection);
        connection = null;
        leader.set(0);
    }

    private static void closeQuietly(Connection candidate) {
        if (candidate == null) {
            return;
        }
        try {
            candidate.close();
        } catch (SQLException e) {
            log.debug("scheduler lock connection close failed: {}", e.toString());
        }
    }
}
