package com.traya.intelligence.incident;

import com.traya.intelligence.correlation.ClickHouseSpanSeriesSource;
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
 * Breaches and recoveries that fail to persist are retried next tick, in order
 * per series, so a transient Postgres outage delays them instead of dropping them.
 */
@Component
class DetectionLoop {

    private static final Logger log = LoggerFactory.getLogger(DetectionLoop.class);
    private static final long RECENT_WINDOW_MILLIS = 90_000;
    private static final long LOOKBACK_MILLIS = 15 * 60_000;
    private static final long STATE_TTL_MILLIS = 2 * 60 * 60_000;
    private static final int MAX_PENDING = 1_000;

    private record Pending(String seriesKey, Runnable store) {}

    private final WindowCatalog catalog;
    private final SeriesStatsSource series;
    private final ClickHouseSpanSeriesSource spans;
    private final RuleSet rules;
    private final IncidentService incidents;
    private final Clock clock;
    private final Map<String, SeriesState> states = new HashMap<>();
    private final Map<String, Long> lastSeen = new HashMap<>();
    private final List<Pending> pending = new ArrayList<>();
    private final Counter breaches;
    private final Counter failures;
    private final Counter spanReadFailures;

    DetectionLoop(
            WindowCatalog catalog,
            SeriesStatsSource series,
            ClickHouseSpanSeriesSource spans,
            RuleSet rules,
            IncidentService incidents,
            Clock clock,
            MeterRegistry meterRegistry) {
        this.catalog = catalog;
        this.series = series;
        this.spans = spans;
        this.rules = rules;
        this.incidents = incidents;
        this.clock = clock;
        this.breaches = Counter.builder("traya_detection_breaches_total").register(meterRegistry);
        this.failures = Counter.builder("traya_detection_failures_total").register(meterRegistry);
        this.spanReadFailures =
                Counter.builder("traya_detection_span_read_failures_total").register(meterRegistry);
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
            tenants = Map.of();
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
        evaluateSpans(now);
        lastSeen.entrySet().removeIf(e -> now - e.getValue() > STATE_TTL_MILLIS);
        states.keySet().retainAll(lastSeen.keySet());
    }

    /** Runs after the metric windows, so a slow or missing ClickHouse never holds those back. */
    private void evaluateSpans(long now) {
        long onset = now - RECENT_WINDOW_MILLIS;
        List<String> tenants;
        try {
            tenants = spans.tenants(onset - LOOKBACK_MILLIS);
        } catch (RuntimeException e) {
            spanReadFailures.increment();
            log.warn("span store unavailable, detecting on metrics only: {}", e.toString());
            return;
        }
        for (String tenantId : tenants) {
            List<SeriesStatsSource.SeriesZ> stats;
            try {
                stats = spans.seriesStats(tenantId, onset, LOOKBACK_MILLIS, now);
            } catch (RuntimeException e) {
                spanReadFailures.increment();
                log.warn("span series unavailable for {}: {}", tenantId, e.toString());
                continue;
            }
            for (SeriesStatsSource.SeriesZ stat : stats) {
                rules.match(stat.metricName()).ifPresent(rule -> evaluate(tenantId, stat, rule, now));
            }
        }
    }

    private void evaluate(String tenantId, SeriesStatsSource.SeriesZ stat, Rule rule, long now) {
        String key = tenantId + ":" + stat.service() + ":" + stat.metricName();
        lastSeen.put(key, now);
        SeriesState state = states.computeIfAbsent(key, k -> new SeriesState());
        state.update(stat.recentMedian(), stat.baseline()::z, now, rule).ifPresent(transition -> {
            if (transition instanceof SeriesState.Transition.Fired fired) {
                breaches.increment();
                store(new Pending(
                        key,
                        () -> incidents.handleBreach(
                                tenantId,
                                stat.service(),
                                stat.metricName(),
                                fired.z(),
                                fired.onsetMillis(),
                                fired.reason())));
            } else {
                store(new Pending(key, () -> incidents.handleRecovery(tenantId, stat.service(), stat.metricName())));
            }
        });
        // a breach fires once, so keep sustained ones out of the staleness sweep
        if (state.phase() == SeriesState.Phase.FIRING) {
            try {
                incidents.touchFiring(tenantId, stat.service(), stat.metricName());
            } catch (RuntimeException e) {
                log.warn("could not refresh firing series {}: {}", key, e.toString());
            }
        }
    }

    private void store(Pending change) {
        // a recovery must not overtake the breach it ends
        boolean waiting = pending.stream().anyMatch(p -> p.seriesKey().equals(change.seriesKey()));
        if (!waiting && tryStore(change)) {
            return;
        }
        if (pending.size() >= MAX_PENDING) {
            // bounded during prolonged outages, oldest changes drop first
            log.error("pending queue full, dropping {}", pending.remove(0).seriesKey());
        }
        pending.add(change);
    }

    private boolean tryStore(Pending change) {
        try {
            change.store().run();
            return true;
        } catch (RuntimeException e) {
            failures.increment();
            log.error("could not store {}, will retry: {}", change.seriesKey(), e.toString());
            return false;
        }
    }

    private void retryPending() {
        List<Pending> retry = new ArrayList<>(pending);
        pending.clear();
        retry.forEach(this::store);
    }
}
