package com.traya.intelligence.incident;

import com.traya.intelligence.dependency.DependencyGraph;
import com.traya.intelligence.detection.Severity;
import com.traya.intelligence.registry.ServiceRegistry;
import com.traya.schema.avro.IncidentEventKind;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final Clock clock;
    private final long staleFiringMillis;
    private final TransactionTemplate transaction;

    IncidentService(
            JdbcTemplate jdbc,
            ServiceRegistry registry,
            DependencyGraph graph,
            IncidentPublisher publisher,
            Clock clock,
            PlatformTransactionManager transactions,
            @Value("${traya.incident.stale-firing-ms:300000}") long staleFiringMillis) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.graph = graph;
        this.publisher = publisher;
        this.clock = clock;
        this.staleFiringMillis = staleFiringMillis;
        this.transaction = new TransactionTemplate(transactions);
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

    @Transactional
    public void handleRecovery(String tenantId, String service, String metric) {
        String seriesKey = tenantId + ":" + service + ":" + metric;
        // the row stays so its peak still counts toward severity, it just stops holding the incident open
        jdbc.update(
                "UPDATE incident_series SET firing = false WHERE series_key = ? AND firing"
                        + " AND incident_id IN (SELECT id FROM incidents WHERE tenant_id = ? AND status <> 'resolved')",
                seriesKey,
                tenantId);
        resolveSettledIncidents();
    }

    /**
     * A series that simply stops reporting never emits a recovery, and the
     * detector's own state machine is in memory too — so after a restart the
     * only thing that can settle an incident is the age of its last breach.
     */
    @Scheduled(fixedDelayString = "#{@clockWiring.realMillis(${traya.incident.sweep-interval-ms:60000})}")
    void sweepStaleFiringSeries() {
        try {
            int settled = jdbc.update(
                    "UPDATE incident_series SET firing = false WHERE firing AND last_fired_at < ?",
                    new Timestamp(clock.millis() - staleFiringMillis));
            if (settled > 0) {
                log.info("{} firing series went stale, settling their incidents", settled);
            }
            // unconditional: a run that settled the series then died leaves an incident
            // no later sweep would ever revisit, which is the strand this exists to prevent
            resolveSettledIncidents();
        } catch (RuntimeException e) {
            // the sweep is the only thing that settles a stranded incident, a silent failure strands it again
            log.error("stale firing sweep failed, retrying next tick", e);
        }
    }

    /** Resolves every unresolved incident that no longer has a firing series. */
    private void resolveSettledIncidents() {
        List<Map<String, Object>> settled =
                jdbc.queryForList("SELECT i.id, i.tenant_id FROM incidents i WHERE i.status <> 'resolved'"
                        + " AND EXISTS (SELECT 1 FROM incident_series s WHERE s.incident_id = i.id)"
                        + " AND NOT EXISTS (SELECT 1 FROM incident_series s WHERE s.incident_id = i.id AND s.firing)");
        for (Map<String, Object> row : settled) {
            // status and timeline together: no later sweep returns to an incident already marked resolved
            transaction.executeWithoutResult(
                    tx -> resolve(String.valueOf(row.get("id")), String.valueOf(row.get("tenant_id"))));
        }
    }

    /**
     * Keeps a still-firing series from ageing out of the sweep. False when no incident holds it any more. The status of
     * the incident is left out on purpose: one closed by hand keeps its firing series, so it does not come straight back.
     */
    public boolean touchFiring(String tenantId, String service, String metric) {
        int held = jdbc.update(
                "UPDATE incident_series SET last_fired_at = ? WHERE series_key = ? AND firing",
                Timestamp.from(clock.instant()),
                tenantId + ":" + service + ":" + metric);
        return held > 0;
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
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update(
                "INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at, created_at,"
                        + " updated_at) VALUES (?, ?, ?, 'open', ?, ?, ?, ?, ?)",
                id,
                tenantId,
                title,
                severity,
                new Timestamp(onsetMillis),
                now,
                now,
                now);
        jdbc.update(
                "INSERT INTO incident_services (incident_id, service_id, role) VALUES (?, ?, 'victim')", id, serviceId);
        timeline(id, onsetMillis, "onset", service, "detected change point");
        timeline(id, clock.millis(), "detect", service, detail);
        recordFiring(id, seriesKey, z);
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
        timeline(incidentId, clock.millis(), "signal", service, detail);
        recordFiring(incidentId, seriesKey, z);
        reassess(incidentId, tenantId);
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
        timeline(incidentId, clock.millis(), "attach", service, detail + " [" + role + "]");
        recordFiring(incidentId, seriesKey, z);
        reassess(incidentId, tenantId);
        publisher.publish(
                tenantId,
                incidentId,
                IncidentEventKind.UPDATED,
                Map.of("service", service, "role", role, "detail", detail));
    }

    /** Upserts the firing row, keeping the highest magnitude this series has reached. */
    private void recordFiring(String incidentId, String seriesKey, double z) {
        jdbc.update(
                "INSERT INTO incident_series (incident_id, series_key, peak_z, firing, last_fired_at)"
                        + " VALUES (?, ?, ?, true, ?) ON CONFLICT (incident_id, series_key)"
                        + " DO UPDATE SET peak_z = greatest(incident_series.peak_z, EXCLUDED.peak_z),"
                        + " firing = true, last_fired_at = EXCLUDED.last_fired_at",
                incidentId,
                seriesKey,
                Math.abs(z),
                Timestamp.from(clock.instant()));
    }

    private void reassess(String incidentId, String tenantId) {
        // recovered series keep their peak: severity records how bad it got, not how bad it is
        Double peak = jdbc.queryForObject(
                "SELECT max(peak_z) FROM incident_series WHERE incident_id = ?", Double.class, incidentId);
        if (peak == null) {
            return;
        }
        int blast = affectedServices(incidentId).size();
        String candidate = Severity.of(peak, blast);
        String current = jdbc.queryForObject("SELECT severity FROM incidents WHERE id = ?", String.class, incidentId);
        if (Severity.outranks(candidate, current)) {
            jdbc.update(
                    "UPDATE incidents SET severity = ?, updated_at = ? WHERE id = ?",
                    candidate,
                    Timestamp.from(clock.instant()),
                    incidentId);
            timeline(incidentId, clock.millis(), "severity", null, current + " -> " + candidate);
        }
    }

    private void resolve(String incidentId, String tenantId) {
        Timestamp now = Timestamp.from(clock.instant());
        int updated = jdbc.update(
                "UPDATE incidents SET status = 'resolved', resolved_at = ?, updated_at = ?"
                        + " WHERE id = ? AND status <> 'resolved'",
                now,
                now,
                incidentId);
        if (updated > 0) {
            timeline(incidentId, clock.millis(), "resolve", null, "all signals recovered");
            publisher.publish(tenantId, incidentId, IncidentEventKind.RESOLVED, Map.of());
            log.info("incident {} resolved", incidentId);
        }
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
