package com.traya.intelligence.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.traya.intelligence.scheduler.SchedulerLease;
import com.traya.security.TestMigrations;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The delivery engine against a real HTTP endpoint that can be made to fail on
 * demand. No Spring context — the sender is a plain component over Postgres and
 * an HTTP client, and the failure paths are the whole point.
 */
@Testcontainers
class WebhookSenderIntegrationTest {

    private static final String TENANT = "tnt_hook";
    private static final String SECRET = "signing-secret";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    private record Received(Map<String, String> headers, String body) {}

    private JdbcTemplate jdbc;
    private SchedulerLease lease;
    private HttpServer server;
    private final List<Received> received = new ArrayList<>();
    private final AtomicInteger responseStatus = new AtomicInteger(200);

    @BeforeAll
    static void migrate() throws Exception {
        TestMigrations.applyPostgres(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @BeforeEach
    void setUp() throws IOException {
        DriverManagerDataSource dataSource =
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("DELETE FROM webhook_deliveries");
        jdbc.update("DELETE FROM incident_outbox");
        jdbc.update("DELETE FROM webhooks");
        jdbc.update("DELETE FROM incident_services");
        jdbc.update("DELETE FROM incidents");
        lease = new SchedulerLease(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword(),
                881_100,
                5_000,
                10_000,
                new SimpleMeterRegistry());
        lease.heartbeat();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        lease.close();
    }

    private void handle(HttpExchange exchange) throws IOException {
        Map<String, String> headers = new java.util.HashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, values.get(0)));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        received.add(new Received(headers, body));
        int status = responseStatus.get();
        exchange.sendResponseHeaders(status, 0);
        exchange.close();
    }

    private String hookUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    private WebhookSender sender(int maxAttempts, long backoffBaseMillis) {
        return new WebhookSender(
                jdbc, lease, 50, maxAttempts, backoffBaseMillis, 600_000, 5_000, new SimpleMeterRegistry());
    }

    /** One pending delivery, wired to the local endpoint. */
    private String seedDelivery(String secret) {
        jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?) ON CONFLICT DO NOTHING", TENANT, TENANT);
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, detected_at)"
                        + " VALUES ('inc_hook', ?, 'checkout latency', 'analyzed', 'high', now())"
                        + " ON CONFLICT DO NOTHING",
                TENANT);
        jdbc.update(
                "INSERT INTO webhooks (id, tenant_id, url, secret) VALUES ('whk_h', ?, ?, ?)",
                TENANT,
                hookUrl(),
                secret);
        jdbc.update(
                "INSERT INTO incident_outbox (id, tenant_id, incident_id, kind, published_at, planned_at)"
                        + " OVERRIDING SYSTEM VALUE VALUES (1, ?, 'inc_hook', 'OPENED', now(), now())",
                TENANT);
        jdbc.update(
                "INSERT INTO webhook_deliveries (id, tenant_id, webhook_id, outbox_id, incident_id, kind,"
                        + " payload, status) VALUES ('dlv_h', ?, 'whk_h', 1, 'inc_hook', 'OPENED',"
                        + " '{\"event\":\"OPENED\"}'::jsonb, 'pending')",
                TENANT);
        return "dlv_h";
    }

    private Map<String, Object> delivery(String id) {
        return jdbc.queryForMap(
                "SELECT status, attempts, next_attempt_at, last_error, delivered_at FROM webhook_deliveries"
                        + " WHERE id = ?",
                id);
    }

    @Test
    void aSuccessfulDeliveryIsMarkedDeliveredWithItsAttemptCount() {
        String id = seedDelivery(SECRET);

        sender(8, 5_000).send();

        Map<String, Object> row = delivery(id);
        assertThat(row.get("status")).isEqualTo("delivered");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("delivered_at")).isNotNull();
        assertThat(row.get("last_error")).isNull();
        assertThat(received).hasSize(1);
    }

    @Test
    void theReceiverCanVerifyTheSignatureAndDeduplicateOnTheDeliveryId() throws Exception {
        String id = seedDelivery(SECRET);

        sender(8, 5_000).send();

        Received request = received.get(0);
        assertThat(request.headers()).containsEntry("X-traya-delivery", id);
        assertThat(request.headers()).containsEntry("X-traya-event", "OPENED");
        assertThat(request.headers()).containsEntry("X-traya-incident", "inc_hook");
        assertThat(request.headers().get("X-traya-signature")).isEqualTo("sha256=" + hmac(SECRET, request.body()));
    }

    @Test
    void anUnsignedEndpointGetsNoSignatureHeader() {
        seedDelivery(null);

        sender(8, 5_000).send();

        assertThat(received.get(0).headers()).doesNotContainKey("X-traya-signature");
    }

    @Test
    void aFailingEndpointIsRetriedLaterRatherThanImmediately() {
        String id = seedDelivery(SECRET);
        responseStatus.set(500);
        WebhookSender sender = sender(8, 5_000);

        sender.send();

        Map<String, Object> row = delivery(id);
        assertThat(row.get("status")).isEqualTo("pending");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat(row.get("last_error")).isEqualTo("HTTP 500");
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isAfter(java.time.Instant.now());

        // not due yet, so a second sweep must not hammer the endpoint
        sender.send();
        assertThat(received).hasSize(1);
        assertThat(delivery(id).get("attempts")).isEqualTo(1);
    }

    @Test
    void aRecoveredEndpointIsDeliveredOnTheNextDueSweep() {
        String id = seedDelivery(SECRET);
        responseStatus.set(503);
        WebhookSender sender = sender(8, 5_000);
        sender.send();

        responseStatus.set(200);
        jdbc.update("UPDATE webhook_deliveries SET next_attempt_at = now() WHERE id = ?", id);
        sender.send();

        assertThat(delivery(id).get("status")).isEqualTo("delivered");
        assertThat(delivery(id).get("attempts")).isEqualTo(2);
        // the same delivery id both times, so the receiver can discard the duplicate
        assertThat(received).hasSize(2);
        assertThat(received.get(1).headers().get("X-traya-delivery"))
                .isEqualTo(received.get(0).headers().get("X-traya-delivery"));
    }

    @Test
    void deliveryIsAbandonedOnceTheAttemptBudgetIsSpent() {
        String id = seedDelivery(SECRET);
        responseStatus.set(500);
        WebhookSender sender = sender(2, 1);

        sender.send();
        jdbc.update("UPDATE webhook_deliveries SET next_attempt_at = now() WHERE id = ?", id);
        sender.send();

        Map<String, Object> row = delivery(id);
        assertThat(row.get("status")).isEqualTo("dead");
        assertThat(row.get("attempts")).isEqualTo(2);
        assertThat(row.get("last_error")).isEqualTo("HTTP 500");

        // a dead delivery stops consuming attempts
        sender.send();
        assertThat(received).hasSize(2);
    }

    @Test
    void anUnreachableEndpointFailsWithoutThrowing() {
        String id = seedDelivery(SECRET);
        jdbc.update("UPDATE webhooks SET url = 'http://127.0.0.1:1/gone' WHERE id = 'whk_h'");

        sender(8, 5_000).send();

        assertThat(delivery(id).get("status")).isEqualTo("pending");
        assertThat(String.valueOf(delivery(id).get("last_error"))).isNotBlank();
    }

    @Test
    void aDisabledEndpointStopsReceivingDeliveries() {
        String id = seedDelivery(SECRET);
        jdbc.update("UPDATE webhooks SET enabled = false WHERE id = 'whk_h'");

        sender(8, 5_000).send();

        assertThat(received).isEmpty();
        assertThat(delivery(id).get("status")).isEqualTo("pending");
    }

    @Test
    void aFollowerReplicaDoesNotDeliver() {
        seedDelivery(SECRET);
        SchedulerLease follower = new SchedulerLease(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword(),
                881_100,
                5_000,
                10_000,
                new SimpleMeterRegistry());
        follower.heartbeat();
        try {
            new WebhookSender(jdbc, follower, 50, 8, 5_000, 600_000, 5_000, new SimpleMeterRegistry()).scheduledSend();
            assertThat(received).isEmpty();
        } finally {
            follower.close();
        }
    }

    @Test
    void backoffGrowsExponentiallyAndStaysUnderTheCap() {
        WebhookSender sender = sender(10, 1_000);

        assertThat(sender.backoffMillis(1)).isBetween(500L, 1_000L);
        assertThat(sender.backoffMillis(4)).isBetween(4_000L, 8_000L);
        for (int attempt = 1; attempt <= 30; attempt++) {
            assertThat(sender.backoffMillis(attempt)).isPositive().isLessThanOrEqualTo(600_000L);
        }
    }

    @Test
    void invalidConfigurationFailsFast() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        assertThatThrownBy(() -> new WebhookSender(jdbc, lease, 0, 8, 5_000, 600_000, 5_000, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("batch-size");
        assertThatThrownBy(() -> new WebhookSender(jdbc, lease, 50, 0, 5_000, 600_000, 5_000, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> new WebhookSender(jdbc, lease, 50, 8, 600_001, 600_000, 5_000, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backoff");
        assertThatThrownBy(() -> new WebhookSender(jdbc, lease, 50, 8, 5_000, 600_000, 0, meters))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout-ms");
    }

    private static String hmac(String secret, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
