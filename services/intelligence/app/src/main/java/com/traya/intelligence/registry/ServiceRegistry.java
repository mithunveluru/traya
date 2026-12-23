package com.traya.intelligence.registry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Auto-discovers tenants and services from telemetry and change events
 * (ARCHITECTURE §6.1). Resolved ids are cached in memory so the hot path
 * costs a map lookup, not a round-trip.
 */
@Component
public class ServiceRegistry {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ConcurrentHashMap<String, String> ids = new ConcurrentHashMap<>();

    ServiceRegistry(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Idempotently registers tenant + service and returns the service's actual
     * id — read back after the upsert, because the row may predate this
     * registry under a different id.
     */
    public String ensureService(String tenantId, String serviceName) {
        return ids.computeIfAbsent(tenantId + "\0" + serviceName, key -> {
            Timestamp now = Timestamp.from(clock.instant());
            jdbc.update(
                    "INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?) ON CONFLICT (id) DO NOTHING",
                    tenantId,
                    tenantId,
                    now);
            jdbc.update(
                    "INSERT INTO services (id, tenant_id, name, created_at) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING",
                    serviceId(tenantId, serviceName),
                    tenantId,
                    serviceName,
                    now);
            return jdbc.queryForObject(
                    "SELECT id FROM services WHERE tenant_id = ? AND name = ? AND environment = 'default'",
                    String.class,
                    tenantId,
                    serviceName);
        });
    }

    static String serviceId(String tenantId, String serviceName) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(tenantId.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(serviceName.getBytes(StandardCharsets.UTF_8));
            return "svc_" + HexFormat.of().formatHex(digest.digest(), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }
}
