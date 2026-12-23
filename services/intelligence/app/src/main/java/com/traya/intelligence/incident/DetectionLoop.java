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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
    // longer keeps the noise of a start or a deploy in what counts as normal
    private static final long LOOKBACK_MILLIS = 10 * 60_000;
    private static final long STATE_TTL_MILLIS = 2 * 60 * 60_000;
    private static final int MAX_PENDING = 1_000;

    private record Pending(String seriesKey, Runnable store) {}

    /** What one tick found across the attribute sets of a metric; {@code worst} is of those firing now. */
    private static final class MetricChange {
        private final String service;
        private final String name;
        private boolean wasFiring;
        private boolean recovered;
        private SeriesState.Transition.Fired worst;
        private String worstAttributes;

        private MetricChange(String service, String name) {
            this.service = service;
            this.name = name;
        }
    }

    private final WindowCatalog catalog;
    private final SeriesStatsSource series;
    private final ClickHouseSpanSeriesSource spans;
    private final RuleSet rules;
    private final IncidentService incidents;
    private final Clock clock;
    private final long staleFiringMillis;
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
            MeterRegistry meterRegistry,
            @Value("${traya.incident.stale-firing-ms:300000}") long staleFiringMillis) {
        this.catalog = catalog;
        this.series = series;
        this.spans = spans;
        this.rules = rules;
        this.incidents = incidents;
        this.clock = clock;
        this.staleFiringMillis = staleFiringMillis;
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
            tenants = catalog.tenantServices(now - RECENT_WINDOW_MILLIS);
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
            evaluateAll(tenantId, stats, now);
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
            evaluateAll(tenantId, stats, now);
        }
    }

    private void evaluateAll(String tenantId, List<SeriesStatsSource.SeriesZ> stats, long now) {
        Map<String, MetricChange> metrics = new LinkedHashMap<>();
        for (SeriesStatsSource.SeriesZ stat : stats) {
            rules.match(stat.metricName(), stat.histogramCount())
                    .ifPresent(rule -> evaluate(
                            tenantId,
                            stat,
                            rule,
                            now,
                            metrics.computeIfAbsent(
                                    stat.service() + ":" + stat.metricName(),
                                    k -> new MetricChange(stat.service(), stat.metricName()))));
        }
        metrics.values().forEach(metric -> report(tenantId, metric, now));
    }

    private void evaluate(String tenantId, SeriesStatsSource.SeriesZ stat, Rule rule, long now, MetricChange metric) {
        String key = tenantId + ":" + stat.service() + ":" + stat.metricName() + "{" + stat.attributes() + "}";
        lastSeen.put(key, now);
        SeriesState state = states.computeIfAbsent(key, k -> new SeriesState());
        metric.wasFiring |= state.phase() == SeriesState.Phase.FIRING;
        state.update(stat.recentMedian(), stat.baseline()::z, now, rule).ifPresent(transition -> {
            if (transition instanceof SeriesState.Transition.Fired) {
                breaches.increment();
            } else {
                metric.recovered = true;
            }
        });
        SeriesState.Transition.Fired fired = state.fired();
        if (fired != null && (metric.worst == null || Math.abs(fired.z()) > Math.abs(metric.worst.z()))) {
            metric.worst = fired;
            metric.worstAttributes = stat.attributes();
        }
    }

    /**
     * An incident knows a metric, not its attribute sets: it breaches with the first and recovers with the last. It
     * breaches again when it still fires but its incident was settled, which happens while it is silent.
     */
    private void report(String tenantId, MetricChange metric, long now) {
        String key = tenantId + ":" + metric.service + ":" + metric.name;
        if (metric.worst != null) {
            boolean known = metric.wasFiring || firesUnseen(key, now);
            if (!known || !isHeld(tenantId, metric, key)) {
                SeriesState.Transition.Fired fired = metric.worst;
                String reason = metric.worstAttributes.isEmpty()
                        ? fired.reason()
                        : fired.reason() + ", " + metric.worstAttributes;
                store(new Pending(
                        key,
                        () -> incidents.handleBreach(
                                tenantId, metric.service, metric.name, fired.z(), fired.onsetMillis(), reason)));
            }
        } else if (metric.recovered && !firesUnseen(key, now)) {
            store(new Pending(key, () -> incidents.handleRecovery(tenantId, metric.service, metric.name)));
        }
    }

    /** Whether a set that reported nothing this tick was firing, and not so long ago that the sweep gives up on it. */
    private boolean firesUnseen(String metricKey, long now) {
        return states.entrySet().stream()
                .filter(e -> e.getValue().phase() == SeriesState.Phase.FIRING
                        && e.getKey().startsWith(metricKey + "{"))
                .mapToLong(e -> now - lastSeen.get(e.getKey()))
                .anyMatch(silent -> silent > 0 && silent <= staleFiringMillis);
    }

    /** Also keeps a sustained breach, which fires only once, out of the staleness sweep. */
    private boolean isHeld(String tenantId, MetricChange metric, String key) {
        if (isWaiting(key)) {
            return true;
        }
        try {
            return incidents.touchFiring(tenantId, metric.service, metric.name);
        } catch (RuntimeException e) {
            log.warn("could not refresh firing series {}: {}", key, e.toString());
            return true;
        }
    }

    private boolean isWaiting(String seriesKey) {
        return pending.stream().anyMatch(p -> p.seriesKey().equals(seriesKey));
    }

    private void store(Pending change) {
        // a recovery must not overtake the breach it ends
        if (!isWaiting(change.seriesKey()) && tryStore(change)) {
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
