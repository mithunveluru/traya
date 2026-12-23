package com.traya.intelligence.dependency;

import com.traya.intelligence.scheduler.SchedulerLease;
import java.sql.Timestamp;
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
 *
 * <p>Every replica builds the same graph from its own replay of
 * traces.events, so one writer is enough and they would only overwrite each
 * other with equivalent rows.
 */
@Component
class EdgeSnapshotter {

    private static final Logger log = LoggerFactory.getLogger(EdgeSnapshotter.class);

    private final DependencyGraph graph;
    private final JdbcTemplate jdbc;
    private final SchedulerLease lease;

    EdgeSnapshotter(DependencyGraph graph, JdbcTemplate jdbc, SchedulerLease lease) {
        this.graph = graph;
        this.jdbc = jdbc;
        this.lease = lease;
    }

    @Scheduled(fixedDelayString = "${traya.dependency.snapshot-interval-ms:60000}")
    void scheduledSnapshot() {
        if (lease.isLeader()) {
            snapshot();
        }
    }

    void snapshot() {
        for (String tenant : graph.tenants()) {
            List<ServiceEdge> edges = graph.edges(tenant);
            try {
                // tenant auto-registration proper lands with the service registry (#9)
                jdbc.update("INSERT INTO tenants (id, name) VALUES (?, ?) ON CONFLICT (id) DO NOTHING", tenant, tenant);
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
                        "DELETE FROM service_edges WHERE tenant_id = ? AND last_seen < now() - interval '30 minutes'",
                        tenant);
            } catch (RuntimeException e) {
                log.warn("service_edges snapshot failed for tenant {}: {}", tenant, e.toString());
            }
        }
    }
}
