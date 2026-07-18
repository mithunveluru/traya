package com.traya.streamprocessor;

import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Batched inserts into the ReplacingMergeTree telemetry tables. Failures
 * propagate so the consumer replays the batch; the circuit breaker fails
 * fast during a ClickHouse outage instead of hammering it.
 */
@Component
class ClickHouseSignalWriter {

    private static final String METRICS_SQL =
            "INSERT INTO metrics (tenant_id, service_name, service_version, name, ts, value,"
                    + " attributes, trace_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String LOGS_SQL =
            "INSERT INTO logs (tenant_id, service_name, service_version, name, severity, ts, body,"
                    + " attributes, trace_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SPANS_SQL =
            "INSERT INTO spans (tenant_id, service_name, service_version, name, ts, duration_ns, trace_id,"
                    + " span_id, parent_span_id, status_code, attributes, idempotency_key)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;
    private final CircuitBreaker breaker;
    private final Timer writeTimer;

    ClickHouseSignalWriter(JdbcTemplate jdbc, MeterRegistry meterRegistry) {
        this.jdbc = jdbc;
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .slidingWindowSize(10)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                .permittedNumberOfCallsInHalfOpenState(1)
                .build());
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        this.breaker = registry.circuitBreaker("clickhouse");
        this.writeTimer =
                Timer.builder("traya_processor_clickhouse_write_seconds").register(meterRegistry);
    }

    /** Throws when ClickHouse is unavailable or the breaker is open; caller replays. */
    void write(List<Signal> signals) {
        if (signals.isEmpty()) {
            return;
        }
        Map<SignalType, List<Signal>> byType = signals.stream().collect(Collectors.groupingBy(Signal::type));
        breaker.executeRunnable(() -> writeTimer.record(() -> {
            insert(byType.get(SignalType.METRIC), METRICS_SQL, ClickHouseSignalWriter::setMetric);
            insert(byType.get(SignalType.LOG), LOGS_SQL, ClickHouseSignalWriter::setLog);
            insert(byType.get(SignalType.TRACE), SPANS_SQL, ClickHouseSignalWriter::setSpan);
        }));
    }

    private interface RowSetter {
        void set(PreparedStatement ps, Signal s) throws SQLException;
    }

    private void insert(List<Signal> rows, String sql, RowSetter setter) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                setter.set(ps, rows.get(i));
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });
    }

    private static void setMetric(PreparedStatement ps, Signal s) throws SQLException {
        ps.setString(1, s.tenantId());
        ps.setString(2, s.serviceName());
        ps.setString(3, orEmpty(s.serviceVersion()));
        ps.setString(4, s.name());
        ps.setTimestamp(5, timestamp(s.timestampUnixNano()));
        ps.setDouble(6, s.value());
        ps.setObject(7, s.attributes());
        ps.setString(8, orEmpty(s.traceId()));
        ps.setString(9, s.idempotencyKey());
    }

    private static void setLog(PreparedStatement ps, Signal s) throws SQLException {
        ps.setString(1, s.tenantId());
        ps.setString(2, s.serviceName());
        ps.setString(3, orEmpty(s.serviceVersion()));
        ps.setString(4, s.name());
        ps.setString(5, s.attributes().getOrDefault("severity", ""));
        ps.setTimestamp(6, timestamp(s.timestampUnixNano()));
        ps.setString(7, orEmpty(s.body()));
        ps.setObject(8, s.attributes());
        ps.setString(9, orEmpty(s.traceId()));
        ps.setString(10, s.idempotencyKey());
    }

    private static void setSpan(PreparedStatement ps, Signal s) throws SQLException {
        ps.setString(1, s.tenantId());
        ps.setString(2, s.serviceName());
        ps.setString(3, orEmpty(s.serviceVersion()));
        ps.setString(4, s.name());
        ps.setTimestamp(5, timestamp(s.timestampUnixNano()));
        ps.setLong(6, s.durationNanos() == null ? 0L : s.durationNanos());
        ps.setString(7, s.traceId());
        ps.setString(8, s.spanId());
        ps.setString(9, orEmpty(s.parentSpanId()));
        ps.setString(10, orEmpty(s.statusCode()));
        ps.setObject(11, s.attributes());
        ps.setString(12, s.idempotencyKey());
    }

    private static Timestamp timestamp(long unixNanos) {
        Timestamp ts = Timestamp.from(Instant.ofEpochSecond(0, unixNanos));
        return ts;
    }

    private static String orEmpty(String v) {
        return v == null ? "" : v;
    }
}
