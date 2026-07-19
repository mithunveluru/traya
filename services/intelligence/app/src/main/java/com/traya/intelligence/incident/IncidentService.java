package com.traya.intelligence.incident;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.detection.Severity;
import com.traya.intelligence.registry.ServiceRegistry;
import com.traya.schema.avro.IncidentEventKind;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Incident lifecycle, grouping, and de-dup (ARCHITECTURE §3.4): a service
 * with an open incident attaches new signals; anomalies on graph-related
 * services collapse into one incident with source/victim roles; severity is
 * recomputed from magnitude × blast radius as the blast grows.
 */
@Component
public class IncidentService {

    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final ServiceRegistry registry;
    private final DependencyGraph graph;
    private final IncidentPublisher publisher;
    // firing series and peak magnitude per open incident; rebuilt naturally as signals re-fire
    private final Map<String, Set<String>> firingSeries = new ConcurrentHashMap<>();
    private final Map<String, Double> peakZ = new ConcurrentHashMap<>();

    IncidentService(JdbcTemplate jdbc, ServiceRegistry registry, DependencyGraph graph, IncidentPublisher publisher) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.graph = graph;
        this.publisher = publisher;
    }

    @Transactional
    public void handleBreach(
            String tenantId, String service, String metric, double z, long onsetMillis, String reason) {
        String seriesKey = tenantId + ":" + service + ":" + metric;
        String detail = String.format(Locale.ROOT, "%s z=%+.1f (%s)", metric, z, reason);

        String own = findOpenIncident(tenantId, Set.of(service));
        if (own != null) {
            attachSignal(own, tenantId, service, seriesKey, detail, z);
            return;
        }

        Set<String> related = new HashSet<>(graph.downstream(tenantId, service, 2));
        related.addAll(graph.upstream(tenantId, service, 2));
        String neighbor = related.isEmpty() ? null : findOpenIncident(tenantId, related);
        if (neighbor != null) {
            attachService(neighbor, tenantId, service, seriesKey, detail, z);
            return;
        }

        openIncident(tenantId, service, metric, seriesKey, detail, z, onsetMillis);
    }

    public void handleRecovery(String tenantId, String service, String metric) {
        String seriesKey = tenantId + ":" + service + ":" + metric;
        firingSeries.forEach((incidentId, series) -> {
            if (series.remove(seriesKey) && series.isEmpty()) {
                resolve(incidentId, tenantId);
            }
        });
    }

    private void openIncident(
            String tenantId,
            String service,
            String metric,
            String seriesKey,
            String detail,
            double z,
            long onsetMillis) {
        String id = "inc_" + HexFormat.of().toHexDigits(RANDOM.nextLong(), 12);
        String severity = Severity.of(Math.abs(z), 1);
        String title = metric + " anomaly on " + service;
        // registers tenant + service first: the incidents row carries FKs to both
        String serviceId = registry.ensureService(tenantId, service);
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at)"
                        + " VALUES (?, ?, ?, 'open', ?, ?, now())",
                id,
                tenantId,
                title,
                severity,
                new Timestamp(onsetMillis));
        jdbc.update(
                "INSERT INTO incident_services (incident_id, service_id, role) VALUES (?, ?, 'victim')", id, serviceId);
        timeline(id, onsetMillis, "onset", service, "detected change point");
        timeline(id, System.currentTimeMillis(), "detect", service, detail);
        firingSeries.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(seriesKey);
        peakZ.put(id, Math.abs(z));
        publisher.publish(
                tenantId,
                id,
                IncidentEventKind.OPENED,
                Map.of(
                        "service", service,
                        "signal", metric,
                        "z", String.format(Locale.ROOT, "%.2f", z),
                        "onset_millis", Long.toString(onsetMillis),
                        "severity", severity,
                        "title", title));
        log.info("incident {} opened: {} [{}]", id, title, severity);
    }

    /** The service is already covered: record the signal, never spawn a duplicate. */
    private void attachSignal(
            String incidentId, String tenantId, String service, String seriesKey, String detail, double z) {
        timeline(incidentId, System.currentTimeMillis(), "signal", service, detail);
        firingSeries
                .computeIfAbsent(incidentId, k -> ConcurrentHashMap.newKeySet())
                .add(seriesKey);
        reassess(incidentId, tenantId, z);
        publisher.publish(
                tenantId, incidentId, IncidentEventKind.UPDATED, Map.of("service", service, "detail", detail));
    }

    /** A related service joined the blast: collapse into one incident with roles. */
    private void attachService(
            String incidentId, String tenantId, String service, String seriesKey, String detail, double z) {
        Set<String> providersOfNew = graph.downstream(tenantId, service, 2);
        Set<String> consumersOfNew = graph.upstream(tenantId, service, 2);
        Set<String> affected = affectedServices(incidentId);

        // the new service provides for existing victims → it is the plausible source
        String role = affected.stream().anyMatch(consumersOfNew::contains) ? "source" : "victim";
        jdbc.update(
                "INSERT INTO incident_services (incident_id, service_id, role) VALUES (?, ?, ?)"
                        + " ON CONFLICT DO NOTHING",
                incidentId,
                registry.ensureService(tenantId, service),
                role);
        // and existing affected services that provide for the new one become sources
        for (String existing : affected) {
            if (providersOfNew.contains(existing)) {
                jdbc.update(
                        "UPDATE incident_services SET role = 'source' WHERE incident_id = ?"
                                + " AND service_id = (SELECT id FROM services WHERE tenant_id = ? AND name = ?)",
                        incidentId,
                        tenantId,
                        existing);
            }
        }
        timeline(incidentId, System.currentTimeMillis(), "attach", service, detail + " [" + role + "]");
        firingSeries
                .computeIfAbsent(incidentId, k -> ConcurrentHashMap.newKeySet())
                .add(seriesKey);
        reassess(incidentId, tenantId, z);
        publisher.publish(
                tenantId,
                incidentId,
                IncidentEventKind.UPDATED,
                Map.of("service", service, "role", role, "detail", detail));
    }

    private void reassess(String incidentId, String tenantId, double z) {
        double peak = peakZ.merge(incidentId, Math.abs(z), Math::max);
        int blast = affectedServices(incidentId).size();
        String candidate = Severity.of(peak, blast);
        String current = jdbc.queryForObject("SELECT severity FROM incidents WHERE id = ?", String.class, incidentId);
        if (Severity.outranks(candidate, current)) {
            jdbc.update("UPDATE incidents SET severity = ?, updated_at = now() WHERE id = ?", candidate, incidentId);
            timeline(incidentId, System.currentTimeMillis(), "severity", null, current + " -> " + candidate);
        }
    }

    private void resolve(String incidentId, String tenantId) {
        int updated = jdbc.update(
                "UPDATE incidents SET status = 'resolved', resolved_at = now(), updated_at = now()"
                        + " WHERE id = ? AND status <> 'resolved'",
                incidentId);
        if (updated > 0) {
            timeline(incidentId, System.currentTimeMillis(), "resolve", null, "all signals recovered");
            publisher.publish(tenantId, incidentId, IncidentEventKind.RESOLVED, Map.of());
            log.info("incident {} resolved", incidentId);
        }
        firingSeries.remove(incidentId);
        peakZ.remove(incidentId);
    }

    private String findOpenIncident(String tenantId, Set<String> services) {
        String placeholders = String.join(",", services.stream().map(s -> "?").toList());
        Object[] args = new Object[services.size() + 1];
        args[0] = tenantId;
        int i = 1;
        for (String service : services) {
            args[i++] = service;
        }
        var ids = jdbc.queryForList(
                "SELECT i.id FROM incidents i"
                        + " JOIN incident_services isv ON isv.incident_id = i.id"
                        + " JOIN services s ON s.id = isv.service_id"
                        + " WHERE i.tenant_id = ? AND i.status <> 'resolved' AND s.name IN (" + placeholders + ")"
                        + " ORDER BY i.detected_at LIMIT 1",
                String.class,
                args);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private Set<String> affectedServices(String incidentId) {
        return new HashSet<>(jdbc.queryForList(
                "SELECT s.name FROM incident_services isv JOIN services s ON s.id = isv.service_id"
                        + " WHERE isv.incident_id = ?",
                String.class,
                incidentId));
    }

    private void timeline(String incidentId, long tsMillis, String type, String service, String detail) {
        jdbc.update(
                "INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail)"
                        + " SELECT ?, coalesce(max(seq), 0) + 1, ?, ?, ?, ? FROM incident_events WHERE incident_id = ?",
                incidentId,
                new Timestamp(tsMillis),
                type,
                service,
                detail,
                incidentId);
    }
}
