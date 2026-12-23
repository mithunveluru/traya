package com.traya.intelligence.incident;

import com.traya.intelligence.correlation.SeriesStatsSource;
import com.traya.intelligence.detection.Rule;
import com.traya.intelligence.detection.RuleSet;
import com.traya.intelligence.detection.SeriesState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic rule + statistical evaluation over the Redis detector windows.
 * Breaches that fail to persist are retried next tick so a transient
 * Postgres outage delays an incident instead of dropping it.
 */
@Component
class DetectionLoop {

    private static final Logger log = LoggerFactory.getLogger(DetectionLoop.class);
    private static final long RECENT_WINDOW_MILLIS = 90_000;
    private static final long LOOKBACK_MILLIS = 15 * 60_000;
    private static final long STATE_TTL_MILLIS = 2 * 60 * 60_000;
    private static final int MAX_PENDING = 1_000;

    private record PendingBreach(String tenantId, String service, String metric, double z, long onset, String reason) {}

    private final WindowCatalog catalog;
    private final SeriesStatsSource series;
    private final RuleSet rules;
    private final IncidentService incidents;
    private final Clock clock;
    private final Map<String, SeriesState> states = new HashMap<>();
    private final Map<String, Long> lastSeen = new HashMap<>();
    private final List<PendingBreach> pending = new ArrayList<>();
    private final Counter breaches;
    private final Counter failures;

    DetectionLoop(
            WindowCatalog catalog,
            SeriesStatsSource series,
            RuleSet rules,
            IncidentService incidents,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.catalog = catalog;
        this.series = series;
        this.rules = rules;
        this.incidents = incidents;
        this.clock = clock;
        this.breaches = Counter.builder("traya_detection_breaches_total").register(meterRegistry);
        this.failures = Counter.builder("traya_detection_failures_total").register(meterRegistry);
        meterRegistry.gauge("traya_detection_tracked_series", states, Map::size);
    }

    @Scheduled(fixedDelayString = "#{@clockWiring.realMillis(${traya.detection.interval-ms:15000})}")
    synchronized void tick() {
        long now = clock.millis();
        retryPending();
        Map<String, Set<String>> tenants;
        try {
            tenants = catalog.tenantServices();
        } catch (RuntimeException e) {
            log.warn("detector window catalog unavailable: {}", e.toString());
            return;
        }
        tenants.forEach((tenantId, services) -> {
            List<SeriesStatsSource.SeriesZ> stats;
            try {
                stats = series.seriesStats(tenantId, services, now - RECENT_WINDOW_MILLIS, LOOKBACK_MILLIS);
            } catch (RuntimeException e) {
                log.warn("series stats unavailable for {}: {}", tenantId, e.toString());
                return;
            }
            for (SeriesStatsSource.SeriesZ stat : stats) {
                rules.match(stat.metricName()).ifPresent(rule -> evaluate(tenantId, stat, rule, now));
            }
        });
        lastSeen.entrySet().removeIf(e -> now - e.getValue() > STATE_TTL_MILLIS);
        states.keySet().retainAll(lastSeen.keySet());
    }

    private void evaluate(String tenantId, SeriesStatsSource.SeriesZ stat, Rule rule, long now) {
        String key = tenantId + ":" + stat.service() + ":" + stat.metricName();
        lastSeen.put(key, now);
        SeriesState state = states.computeIfAbsent(key, k -> new SeriesState());
        state.update(stat.recentMedian(), stat.baseline()::z, now, rule).ifPresent(transition -> {
            if (transition instanceof SeriesState.Transition.Fired fired) {
                breaches.increment();
                dispatch(new PendingBreach(
                        tenantId, stat.service(), stat.metricName(), fired.z(), fired.onsetMillis(), fired.reason()));
            } else {
                incidents.handleRecovery(tenantId, stat.service(), stat.metricName());
            }
        });
        // a breach fires once, so keep sustained ones out of the staleness sweep
        if (state.phase() == SeriesState.Phase.FIRING) {
            incidents.touchFiring(tenantId, stat.service(), stat.metricName());
        }
    }

    private void dispatch(PendingBreach breach) {
        try {
            incidents.handleBreach(
                    breach.tenantId(), breach.service(), breach.metric(), breach.z(), breach.onset(), breach.reason());
        } catch (RuntimeException e) {
            failures.increment();
            if (pending.size() >= MAX_PENDING) {
                // bounded during prolonged outages, oldest breaches drop first
                pending.remove(0);
                log.error("pending breach queue full, dropping oldest");
            }
            log.error("incident persistence failed, will retry: {}", e.toString());
            pending.add(breach);
        }
    }

    private void retryPending() {
        if (pending.isEmpty()) {
            return;
        }
        List<PendingBreach> retry = new ArrayList<>(pending);
        pending.clear();
        retry.forEach(this::dispatch);
    }
}
