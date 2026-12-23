package com.traya.intelligence.incident;

import com.traya.intelligence.correlation.SeriesStatsSource;
import com.traya.intelligence.detection.Rule;
import com.traya.intelligence.detection.RuleSet;
import com.traya.intelligence.detection.SeriesState;
import com.traya.intelligence.detection.SeriesStateStore;
import com.traya.intelligence.scheduler.SchedulerLease;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic rule + statistical evaluation over the Redis detector windows, run
 * by whichever replica holds the scheduler lease.
 *
 * <p>State advances only after its side effect is durable: a breach that fails
 * to persist leaves the series in SUSPECTED with its original onset, so the
 * next tick re-fires the same window instead of losing it. The reverse gap —
 * a write that succeeded and a state save that did not — re-attaches a signal
 * to the incident it just opened, which grouping absorbs.
 */
@Component
class DetectionLoop {

    private static final Logger log = LoggerFactory.getLogger(DetectionLoop.class);
    private static final long RECENT_WINDOW_MILLIS = 90_000;
    private static final long LOOKBACK_MILLIS = 15 * 60_000;

    private record Evaluation(String seriesKey, SeriesStatsSource.SeriesZ stat, Rule rule) {}

    private final WindowCatalog catalog;
    private final SeriesStatsSource series;
    private final RuleSet rules;
    private final IncidentService incidents;
    private final SeriesStateStore states;
    private final SchedulerLease lease;
    private final AtomicInteger tracked = new AtomicInteger();
    private final Counter breaches;
    private final Counter failures;

    DetectionLoop(
            WindowCatalog catalog,
            SeriesStatsSource series,
            RuleSet rules,
            IncidentService incidents,
            SeriesStateStore states,
            SchedulerLease lease,
            MeterRegistry meterRegistry) {
        this.catalog = catalog;
        this.series = series;
        this.rules = rules;
        this.incidents = incidents;
        this.states = states;
        this.lease = lease;
        this.breaches = Counter.builder("traya_detection_breaches_total").register(meterRegistry);
        this.failures = Counter.builder("traya_detection_failures_total").register(meterRegistry);
        meterRegistry.gauge("traya_detection_tracked_series", tracked);
    }

    @Scheduled(fixedDelayString = "${traya.detection.interval-ms:15000}")
    void tick() {
        if (!lease.isLeader()) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Set<String>> tenants;
        try {
            tenants = catalog.tenantServices();
        } catch (RuntimeException e) {
            log.warn("detector window catalog unavailable: {}", e.toString());
            return;
        }
        int evaluated = 0;
        for (Map.Entry<String, Set<String>> tenant : tenants.entrySet()) {
            evaluated += evaluateTenant(tenant.getKey(), tenant.getValue(), now);
        }
        tracked.set(evaluated);
    }

    private int evaluateTenant(String tenantId, Set<String> services, long now) {
        List<SeriesStatsSource.SeriesZ> stats;
        try {
            stats = series.seriesStats(tenantId, services, now - RECENT_WINDOW_MILLIS, LOOKBACK_MILLIS);
        } catch (RuntimeException e) {
            log.warn("series stats unavailable for {}: {}", tenantId, e.toString());
            return 0;
        }

        List<Evaluation> work = new ArrayList<>();
        for (SeriesStatsSource.SeriesZ stat : stats) {
            rules.match(stat.metricName())
                    .ifPresent(rule -> work.add(
                            new Evaluation(tenantId + ":" + stat.service() + ":" + stat.metricName(), stat, rule)));
        }
        if (work.isEmpty()) {
            return 0;
        }

        Map<String, SeriesState.Snapshot> stored;
        try {
            stored = states.load(work.stream().map(Evaluation::seriesKey).toList());
        } catch (RuntimeException e) {
            log.warn("detector state unavailable for {}: {}", tenantId, e.toString());
            return 0;
        }

        Map<String, SeriesState.Snapshot> advanced = new LinkedHashMap<>();
        for (Evaluation evaluation : work) {
            SeriesState.Snapshot before = stored.get(evaluation.seriesKey());
            SeriesState state = before == null ? new SeriesState() : SeriesState.restore(before);
            Optional<SeriesState.Transition> transition =
                    state.update(evaluation.stat().z(), evaluation.stat().recentMedian(), now, evaluation.rule());
            if (applied(tenantId, evaluation, transition, state.phase())) {
                advanced.put(evaluation.seriesKey(), state.snapshot());
            }
        }

        try {
            states.save(advanced);
        } catch (RuntimeException e) {
            log.error("detector state save failed for {}, replaying next tick: {}", tenantId, e.toString());
        }
        return work.size();
    }

    /** Applies a transition's side effects; false leaves the stored state untouched. */
    private boolean applied(
            String tenantId,
            Evaluation evaluation,
            Optional<SeriesState.Transition> transition,
            SeriesState.Phase phase) {
        String service = evaluation.stat().service();
        String metric = evaluation.stat().metricName();
        try {
            if (transition.orElse(null) instanceof SeriesState.Transition.Fired fired) {
                incidents.handleBreach(tenantId, service, metric, fired.z(), fired.onsetMillis(), fired.reason());
                breaches.increment();
            } else if (transition.isPresent()) {
                incidents.handleRecovery(tenantId, service, metric);
            }
            if (phase == SeriesState.Phase.FIRING) {
                // a breach fires once, so keep sustained ones out of the staleness sweep
                incidents.touchFiring(tenantId, service, metric);
            }
            return true;
        } catch (RuntimeException e) {
            failures.increment();
            log.error("incident write failed for {}, retrying next tick: {}", evaluation.seriesKey(), e.toString());
            return false;
        }
    }
}
