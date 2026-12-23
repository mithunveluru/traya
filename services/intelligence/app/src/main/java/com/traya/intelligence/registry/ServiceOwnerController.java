package com.traya.intelligence.registry;

import com.traya.intelligence.AuthContext;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Who owns a service. Ownership is what makes a notification routable and a
 * postmortem answerable, so it rides along with both.
 */
@RestController
class ServiceOwnerController {

    record OwnerRequest(String owner, String contact) {}

    private final JdbcTemplate jdbc;
    private final ServiceRegistry registry;

    ServiceOwnerController(JdbcTemplate jdbc, ServiceRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
    }

    @PutMapping("/api/v1/services/{name}/owner")
    Map<String, Object> setOwner(@PathVariable String name, @RequestBody OwnerRequest request, Authentication auth) {
        if (request.owner() == null || request.owner().isBlank()) {
            throw new IllegalArgumentException("owner is required");
        }
        String tenant = AuthContext.tenant(auth);
        // registers the service if telemetry has not discovered it yet
        String serviceId = registry.ensureService(tenant, name);
        jdbc.update(
                "INSERT INTO service_owners (service_id, tenant_id, owner, contact) VALUES (?, ?, ?, ?)"
                        + " ON CONFLICT (service_id) DO UPDATE SET owner = EXCLUDED.owner,"
                        + " contact = EXCLUDED.contact, updated_at = now()",
                serviceId,
                tenant,
                request.owner(),
                request.contact());
        return Map.of("service", name, "owner", request.owner());
    }

    @GetMapping("/api/v1/services/{name}/owner")
    Map<String, Object> owner(@PathVariable String name, Authentication auth) {
        return jdbc
                .queryForList(
                        "SELECT o.owner, o.contact FROM service_owners o JOIN services s ON s.id = o.service_id"
                                + " WHERE o.tenant_id = ? AND s.name = ?",
                        AuthContext.tenant(auth),
                        name)
                .stream()
                .findFirst()
                .map(row -> Map.of(
                        "service",
                        (Object) name,
                        "owner",
                        row.get("owner"),
                        "contact",
                        row.get("contact") == null ? "" : row.get("contact")))
                .orElseThrow(() -> new java.util.NoSuchElementException("No owner for service " + name));
    }
}
