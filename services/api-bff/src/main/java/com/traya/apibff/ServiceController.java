package com.traya.apibff;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

/** Discovered services + rolling health (§7.1); health comes from the live graph in intelligence. */
@RestController
class ServiceController {

    private static final Logger log = LoggerFactory.getLogger(ServiceController.class);

    private final JdbcTemplate jdbc;
    private final JdbcTemplate clickhouse;
    private final RestClient intelligence;

    ServiceController(
            JdbcTemplate jdbc, @Qualifier("clickhouseJdbcTemplate") JdbcTemplate clickhouse, RestClient intelligence) {
        this.jdbc = jdbc;
        this.clickhouse = clickhouse;
        this.intelligence = intelligence;
    }

    @GetMapping("/api/v1/services")
    Map<String, Object> list(Authentication auth) {
        String tenant = AuthContext.tenant(auth);
        Map<String, Double> health = graphHealth(tenant);
        List<Map<String, Object>> services = jdbc
                .queryForList("SELECT id, name, environment FROM services WHERE tenant_id = ? ORDER BY name", tenant)
                .stream()
                .map(row -> {
                    Map<String, Object> service = new LinkedHashMap<String, Object>();
                    String name = String.valueOf(row.get("name"));
                    service.put("id", row.get("id"));
                    service.put("name", name);
                    service.put("environment", row.get("environment"));
                    service.put("health", health.get(name));
                    service.put("status", statusOf(health.get(name)));
                    service.put("open_incidents", openIncidents(tenant, String.valueOf(row.get("id"))));
                    return service;
                })
                .toList();
        return Map.of("data", services);
    }

    @GetMapping("/api/v1/services/{id}/health")
    Map<String, Object> health(Authentication auth, @PathVariable String id) {
        String tenant = AuthContext.tenant(auth);
        List<Map<String, Object>> rows =
                jdbc.queryForList("SELECT id, name FROM services WHERE tenant_id = ? AND id = ?", tenant, id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("No service " + id + " for tenant " + tenant);
        }
        String name = String.valueOf(rows.get(0).get("name"));
        Double health = graphHealth(tenant).get(name);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", name);
        body.put("health", health);
        body.put("status", statusOf(health));
        body.put("signals", recentSignals(tenant, name));
        body.put("open_incidents", openIncidents(tenant, id));
        return body;
    }

    /** Last-5-minute averages of the service's series — the "key signals" panel. */
    private Map<String, Object> recentSignals(String tenant, String serviceName) {
        Map<String, Object> signals = new LinkedHashMap<>();
        try {
            clickhouse
                    .queryForList(
                            "SELECT name, avg(value) AS value FROM metrics FINAL"
                                    + " WHERE tenant_id = ? AND service_name = ? AND ts >= now() - INTERVAL 5 MINUTE"
                                    + " GROUP BY name ORDER BY name LIMIT 12",
                            tenant,
                            serviceName)
                    .forEach(row -> signals.put(String.valueOf(row.get("name")), row.get("value")));
        } catch (RuntimeException e) {
            log.warn("clickhouse signals unavailable for {}: {}", serviceName, e.toString());
        }
        return signals;
    }

    private List<String> openIncidents(String tenant, String serviceId) {
        return jdbc.queryForList(
                "SELECT i.id FROM incidents i JOIN incident_services isv ON isv.incident_id = i.id"
                        + " WHERE i.tenant_id = ? AND isv.service_id = ? AND i.status <> 'resolved'",
                String.class,
                tenant,
                serviceId);
    }

    /** Node health from the live dependency graph; absence degrades to unknown, not failure. */
    private Map<String, Double> graphHealth(String tenant) {
        Map<String, Double> health = new LinkedHashMap<>();
        try {
            JsonNode graph = intelligence
                    .get()
                    .uri("/api/v1/dependencies?tenant={tenant}", tenant)
                    .retrieve()
                    .body(JsonNode.class);
            if (graph != null) {
                for (JsonNode node : graph.path("nodes")) {
                    health.put(node.path("name").asText(), node.path("health").asDouble());
                }
            }
        } catch (RuntimeException e) {
            log.warn("dependency graph unavailable: {}", e.toString());
        }
        return health;
    }

    private static String statusOf(Double health) {
        if (health == null) {
            return "unknown";
        }
        if (health >= 0.9) {
            return "healthy";
        }
        return health >= 0.6 ? "degraded" : "critical";
    }
}
