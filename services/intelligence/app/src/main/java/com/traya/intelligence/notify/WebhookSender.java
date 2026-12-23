package com.traya.intelligence.notify;

import com.traya.intelligence.scheduler.SchedulerLease;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Delivers planned webhooks out of band.
 *
 * <p>Nothing here runs on a request thread: a responder acknowledging an
 * incident writes a row and returns, and delivery happens on the next sweep.
 * Each attempt is recorded on the delivery row, so a failed endpoint leaves an
 * explanation rather than a silence.
 *
 * <p>Retries are bounded — exponential backoff with jitter up to a cap, then
 * the delivery is marked {@code dead} and stops consuming attempts. Receivers
 * deduplicate on the {@code X-Traya-Delivery} header, which is stable across
 * every attempt of the same delivery.
 */
@Component
class WebhookSender {

    private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);
    private static final String HMAC = "HmacSHA256";

    private final JdbcTemplate jdbc;
    private final SchedulerLease lease;
    private final HttpClient http;
    private final int batchSize;
    private final int maxAttempts;
    private final long backoffBaseMillis;
    private final long backoffMaxMillis;
    private final Duration timeout;
    private final Counter delivered;
    private final Counter retried;
    private final Counter dead;

    WebhookSender(
            JdbcTemplate jdbc,
            SchedulerLease lease,
            @Value("${traya.webhook.batch-size:50}") int batchSize,
            @Value("${traya.webhook.max-attempts:8}") int maxAttempts,
            @Value("${traya.webhook.backoff-base-ms:5000}") long backoffBaseMillis,
            @Value("${traya.webhook.backoff-max-ms:600000}") long backoffMaxMillis,
            @Value("${traya.webhook.timeout-ms:10000}") long timeoutMillis,
            MeterRegistry meterRegistry) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("traya.webhook.batch-size must be > 0, got " + batchSize);
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("traya.webhook.max-attempts must be > 0, got " + maxAttempts);
        }
        if (backoffBaseMillis <= 0 || backoffMaxMillis < backoffBaseMillis) {
            throw new IllegalArgumentException("traya.webhook backoff must satisfy 0 < base <= max");
        }
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("traya.webhook.timeout-ms must be > 0, got " + timeoutMillis);
        }
        this.jdbc = jdbc;
        this.lease = lease;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
        this.backoffBaseMillis = backoffBaseMillis;
        this.backoffMaxMillis = backoffMaxMillis;
        this.timeout = Duration.ofMillis(timeoutMillis);
        this.http = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.delivered = Counter.builder("traya_webhook_delivered_total").register(meterRegistry);
        this.retried = Counter.builder("traya_webhook_retries_total").register(meterRegistry);
        this.dead = Counter.builder("traya_webhook_dead_total").register(meterRegistry);
        meterRegistry.gauge("traya_webhook_pending", this, WebhookSender::pendingCount);
    }

    @Scheduled(fixedDelayString = "${traya.webhook.send-interval-ms:2000}")
    void scheduledSend() {
        if (lease.isLeader()) {
            send();
        }
    }

    void send() {
        List<Map<String, Object>> due;
        try {
            due = jdbc.queryForList(
                    "SELECT d.id, d.webhook_id, d.incident_id, d.kind, d.payload, d.attempts, w.url, w.secret"
                            + " FROM webhook_deliveries d JOIN webhooks w ON w.id = d.webhook_id"
                            + " WHERE d.status = 'pending' AND d.next_attempt_at <= now() AND w.enabled"
                            + " ORDER BY d.next_attempt_at LIMIT ?",
                    batchSize);
        } catch (RuntimeException e) {
            log.error("webhook delivery read failed, retrying next tick: {}", e.toString());
            return;
        }
        for (Map<String, Object> delivery : due) {
            attempt(delivery);
        }
    }

    private void attempt(Map<String, Object> delivery) {
        String id = String.valueOf(delivery.get("id"));
        String payload = String.valueOf(delivery.get("payload"));
        int attempts = ((Number) delivery.get("attempts")).intValue() + 1;
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(String.valueOf(delivery.get("url"))))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "traya-webhook/1")
                    .header("X-Traya-Delivery", id)
                    .header("X-Traya-Event", String.valueOf(delivery.get("kind")))
                    .header("X-Traya-Incident", String.valueOf(delivery.get("incident_id")))
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            Object secret = delivery.get("secret");
            if (secret != null) {
                request.header("X-Traya-Signature", "sha256=" + sign(String.valueOf(secret), payload));
            }
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                succeed(id, attempts);
            } else {
                fail(id, attempts, "HTTP " + response.statusCode());
            }
        } catch (IOException | IllegalArgumentException e) {
            fail(id, attempts, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(id, attempts, "interrupted");
        }
    }

    private void succeed(String id, int attempts) {
        jdbc.update(
                "UPDATE webhook_deliveries SET status = 'delivered', delivered_at = now(), attempts = ?,"
                        + " last_error = NULL WHERE id = ?",
                attempts,
                id);
        delivered.increment();
    }

    private void fail(String id, int attempts, String error) {
        if (attempts >= maxAttempts) {
            jdbc.update(
                    "UPDATE webhook_deliveries SET status = 'dead', attempts = ?, last_error = ? WHERE id = ?",
                    attempts,
                    error,
                    id);
            dead.increment();
            log.error("webhook delivery {} exhausted {} attempts, giving up: {}", id, attempts, error);
            return;
        }
        long delay = backoffMillis(attempts);
        jdbc.update(
                "UPDATE webhook_deliveries SET attempts = ?, last_error = ?, next_attempt_at = ? WHERE id = ?",
                attempts,
                error,
                new Timestamp(System.currentTimeMillis() + delay),
                id);
        retried.increment();
        log.warn("webhook delivery {} attempt {} failed, retrying in {}ms: {}", id, attempts, delay, error);
    }

    /** Exponential with jitter, capped — a dead endpoint must not become a hot loop. */
    long backoffMillis(int attempts) {
        long exponential = backoffBaseMillis << Math.min(attempts - 1, 20);
        long capped = Math.min(exponential, backoffMaxMillis);
        return capped / 2 + ThreadLocalRandom.current().nextLong(capped / 2 + 1);
    }

    private static String sign(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            throw new IllegalStateException("webhook signing unavailable", e);
        }
    }

    private double pendingCount() {
        try {
            Long count =
                    jdbc.queryForObject("SELECT count(*) FROM webhook_deliveries WHERE status = 'pending'", Long.class);
            return count == null ? 0 : count;
        } catch (RuntimeException e) {
            return -1;
        }
    }
}
