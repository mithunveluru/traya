package com.traya.intelligence.dependency;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically snapshots the in-memory graph to Postgres service_edges. The
 * snapshot serves queries and history; rebuild-on-boot comes from Kafka
 * replay, so this is write-only.
 */
@Component
class EdgeSnapshotter {

    private static final Logger log = LoggerFactory.getLogger(EdgeSnapshotter.class);

    private final DependencyGraph graph;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    EdgeSnapshotter(DependencyGraph graph, JdbcTemplate jdbc, Clock clock) {
        this.graph = graph;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "#{@clockWiring.realMillis(${traya.dependency.snapshot-interval-ms:60000})}")
    void snapshot() {
        for (String tenant : graph.tenants()) {
            List<ServiceEdge> edges = graph.edges(tenant);
            try {
                // tenant auto-registration proper lands with the service registry (#9)
                jdbc.update(
                        "INSERT INTO tenants (id, name, created_at) VALUES (?, ?, ?) ON CONFLICT (id) DO NOTHING",
                        tenant,
                        tenant,
                        Timestamp.from(clock.instant()));
                for (ServiceEdge edge : edges) {
                    jdbc.update(
                            "INSERT INTO service_edges (tenant_id, caller, callee, weight, last_seen)"
                                    + " VALUES (?, ?, ?, ?, ?)"
                                    + " ON CONFLICT (tenant_id, caller, callee)"
                                    + " DO UPDATE SET weight = EXCLUDED.weight, last_seen = EXCLUDED.last_seen",
                            tenant,
                            edge.caller(),
                            edge.callee(),
                            edge.weight(),
                            new Timestamp(edge.lastSeenMillis()));
                }
                jdbc.update(
                        "DELETE FROM service_edges WHERE tenant_id = ? AND last_seen < ?",
                        tenant,
                        Timestamp.from(clock.instant().minus(Duration.ofMinutes(30))));
            } catch (RuntimeException e) {
                log.warn("service_edges snapshot failed for tenant {}: {}", tenant, e.toString());
            }
        }
    }
}
