package com.traya.intelligence.notify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traya.intelligence.incident.IncidentPublisher;
import com.traya.intelligence.scheduler.SchedulerLease;
import com.traya.schema.avro.IncidentEventKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drains the outbox: publishes each recorded event to Kafka, then plans the
 * webhook deliveries it earns.
 *
 * <p>Both steps are marked separately, so a Kafka outage does not re-plan
 * deliveries and a planning failure does not re-publish. Each step is
 * at-least-once — publishing before marking, and planning behind a unique
 * constraint on {@code (webhook_id, outbox_id)} so a replay inserts nothing.
 *
 * <p>Leader-owned, because two relays would double-publish.
 */
@Component
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final IncidentPublisher publisher;
    private final NotificationPolicy policy;
    private final WebhookPayloads payloads;
    private final SchedulerLease lease;
    private final int batchSize;
    private final Counter published;
    private final Counter planned;
    private final Counter suppressed;
    private final Counter failures;

    OutboxRelay(
            JdbcTemplate jdbc,
            IncidentPublisher publisher,
            NotificationPolicy policy,
            WebhookPayloads payloads,
            SchedulerLease lease,
            @Value("${traya.outbox.batch-size:100}") int batchSize,
            MeterRegistry meterRegistry) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("traya.outbox.batch-size must be > 0, got " + batchSize);
        }
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.policy = policy;
        this.payloads = payloads;
        this.lease = lease;
        this.batchSize = batchSize;
        this.published = Counter.builder("traya_outbox_published_total").register(meterRegistry);
        this.planned = Counter.builder("traya_outbox_planned_total").register(meterRegistry);
        this.suppressed =
                Counter.builder("traya_notifications_suppressed_total").register(meterRegistry);
        this.failures = Counter.builder("traya_outbox_failures_total").register(meterRegistry);
        meterRegistry.gauge("traya_outbox_pending", this, OutboxRelay::pendingCount);
    }

    @Scheduled(fixedDelayString = "${traya.outbox.relay-interval-ms:1000}")
    void scheduledRelay() {
        if (lease.isLeader()) {
            relay();
        }
    }

    void relay() {
        List<Map<String, Object>> pending;
        try {
            pending = jdbc.queryForList(
                    "SELECT id, tenant_id, incident_id, kind, detail, occurred_at, published_at, planned_at"
                            + " FROM incident_outbox WHERE published_at IS NULL OR planned_at IS NULL"
                            + " ORDER BY id LIMIT ?",
                    batchSize);
        } catch (RuntimeException e) {
            failures.increment();
            log.error("outbox read failed, retrying next tick: {}", e.toString());
            return;
        }
        for (Map<String, Object> row : pending) {
            drain(row);
        }
    }

    private void drain(Map<String, Object> row) {
        long id = ((Number) row.get("id")).longValue();
        try {
            if (row.get("published_at") == null) {
                publish(row);
                jdbc.update("UPDATE incident_outbox SET published_at = now() WHERE id = ?", id);
                published.increment();
            }
            if (row.get("planned_at") == null) {
                plan(row);
                jdbc.update("UPDATE incident_outbox SET planned_at = now() WHERE id = ?", id);
            }
        } catch (RuntimeException e) {
            failures.increment();
            log.error("outbox row {} stalled, retrying next tick: {}", id, e.toString());
        }
    }

    private void publish(Map<String, Object> row) {
        publisher.publish(
                String.valueOf(row.get("tenant_id")),
                String.valueOf(row.get("incident_id")),
                IncidentEventKind.valueOf(String.valueOf(row.get("kind"))),
                payloadDetail(String.valueOf(row.get("detail"))));
    }

    /** One pending delivery per enabled endpoint, unless policy says nobody is told. */
    private void plan(Map<String, Object> row) {
        String kind = String.valueOf(row.get("kind"));
        String tenantId = String.valueOf(row.get("tenant_id"));
        String incidentId = String.valueOf(row.get("incident_id"));
        Timestamp occurredAt = (Timestamp) row.get("occurred_at");
        if (!policy.notifiable(kind)) {
            return;
        }
        if (policy.suppressed(tenantId, incidentId, occurredAt.getTime())) {
            suppressed.increment();
            log.info("notification for {} {} suppressed by a maintenance window", incidentId, kind);
            return;
        }
        List<Map<String, Object>> webhooks =
                jdbc.queryForList("SELECT id FROM webhooks WHERE tenant_id = ? AND enabled ORDER BY id", tenantId);
        if (webhooks.isEmpty()) {
            return;
        }
        String payload = payloads.render(incidentId, kind, occurredAt, String.valueOf(row.get("detail")));
        long outboxId = ((Number) row.get("id")).longValue();
        for (Map<String, Object> webhook : webhooks) {
            int inserted = jdbc.update(
                    "INSERT INTO webhook_deliveries (id, tenant_id, webhook_id, outbox_id, incident_id, kind,"
                            + " payload, status) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, 'pending')"
                            + " ON CONFLICT (webhook_id, outbox_id) DO NOTHING",
                    "dlv_" + HexFormat.of().toHexDigits(RANDOM.nextLong(), 12),
                    tenantId,
                    webhook.get("id"),
                    outboxId,
                    incidentId,
                    kind,
                    payload);
            if (inserted > 0) {
                planned.increment();
            }
        }
    }

    private static Map<String, String> payloadDetail(String detailJson) {
        Map<String, String> detail = new HashMap<>();
        try {
            JSON.readTree(detailJson)
                    .fields()
                    .forEachRemaining(
                            field -> detail.put(field.getKey(), field.getValue().asText()));
        } catch (JsonProcessingException e) {
            log.warn("outbox detail unreadable, publishing without it: {}", e.toString());
        }
        return detail;
    }

    private double pendingCount() {
        try {
            Long count = jdbc.queryForObject(
                    "SELECT count(*) FROM incident_outbox WHERE published_at IS NULL OR planned_at IS NULL",
                    Long.class);
            return count == null ? 0 : count;
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
