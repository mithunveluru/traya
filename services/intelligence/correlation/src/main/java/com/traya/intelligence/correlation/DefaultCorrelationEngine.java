package com.traya.intelligence.correlation;

import com.traya.intelligence.dependency.DependencyGraph;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gathers candidates from the blast window (changes, metric anomalies, error
 * spans) over the 2-hop dependency closure, scores them, and collects
 * negative evidence. Lookback widens adaptively when the window is empty.
 */
public final class DefaultCorrelationEngine implements CorrelationEngine {

    static final double ANOMALY_Z_THRESHOLD = 3.0;
    static final double NORMAL_Z_THRESHOLD = 1.5;

    // detected onset lags true data onset (detection ticks + sustain windows);
    // causes spike just BEFORE onset, so the anomaly window starts this much earlier
    static final long PRE_ONSET_SLACK_MILLIS = 90_000;

    private final ChangeEventSource changes;
    private final SeriesStatsSource series;
    private final ErrorSpanSource errorSpans;
    private final DependencyGraph graph;
    private final CandidateScorer scorer;
    private final long lookbackMillis;
    private final long extendedLookbackMillis;
    private final long settleMillis;

    public DefaultCorrelationEngine(
            ChangeEventSource changes,
            SeriesStatsSource series,
            ErrorSpanSource errorSpans,
            DependencyGraph graph,
            ScoringWeights weights,
            long lookbackMillis,
            long extendedLookbackMillis,
            long settleMillis) {
        this.changes = changes;
        this.series = series;
        this.errorSpans = errorSpans;
        this.graph = graph;
        this.scorer = new CandidateScorer(weights);
        this.lookbackMillis = lookbackMillis;
        this.extendedLookbackMillis = extendedLookbackMillis;
        this.settleMillis = settleMillis;
    }

    @Override
    public CorrelationResult correlate(Symptom symptom) {
        Set<String> closure = closure(symptom);
        // ordered + deduped: the same source read in two passes must appear once
        Set<String> degraded = new LinkedHashSet<>();
        long lookback = lookbackMillis;
        List<Candidate> candidates = gather(symptom, closure, lookback, degraded);
        if (candidates.isEmpty() && extendedLookbackMillis > lookback) {
            // adaptive window: a quiet blast radius earns a longer look back
            lookback = extendedLookbackMillis;
            candidates = gather(symptom, closure, lookback, degraded);
        }
        List<ScoredCandidate> scored = scorer.score(symptom, candidates, graph, settleMillis);
        return new CorrelationResult(
                symptom, lookback, scored, negativeEvidence(symptom, lookback, degraded), List.copyOf(degraded));
    }

    private Set<String> closure(Symptom symptom) {
        Set<String> closure = new HashSet<>();
        closure.add(symptom.service());
        closure.addAll(graph.upstream(symptom.tenantId(), symptom.service(), 2));
        closure.addAll(graph.downstream(symptom.tenantId(), symptom.service(), 2));
        return closure;
    }

    private static final System.Logger LOG = System.getLogger(DefaultCorrelationEngine.class.getName());

    /** §8: a store outage degrades analysis to "score on present evidence", it never fails it. */
    private static <T> Collection<T> presentEvidence(
            String source, Set<String> degraded, java.util.function.Supplier<? extends Collection<T>> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "{0} unavailable, correlating without it: {1}", source, e.toString());
            degraded.add(source);
            return List.of();
        }
    }

    private List<Candidate> gather(Symptom symptom, Set<String> closure, long lookback, Set<String> degraded) {
        long from = symptom.onsetMillis() - lookback;
        long to = symptom.onsetMillis() + settleMillis;
        List<Candidate> candidates = new ArrayList<>();

        for (var change : presentEvidence(
                "change log", degraded, () -> changes.changesBetween(symptom.tenantId(), closure, from, to))) {
            Candidate.Type type = "infra".equals(change.eventType()) ? Candidate.Type.INFRA : Candidate.Type.CHANGE;
            String description = change.eventType()
                    + (change.version() == null ? "" : " " + change.version())
                    + " on " + change.service();
            candidates.add(
                    new Candidate(type, change.service(), description, change.occurredAtMillis(), 0, change.id()));
        }

        for (var stat : presentEvidence(
                "metric windows",
                degraded,
                () -> worstPerMetric(series.changes(
                        symptom.tenantId(), closure, symptom.onsetMillis() - PRE_ONSET_SLACK_MILLIS, lookback)))) {
            boolean isSymptomItself = stat.service().equals(symptom.service())
                    && stat.metricName().equals(symptom.signalName());
            if (Math.abs(stat.z()) >= ANOMALY_Z_THRESHOLD && !isSymptomItself) {
                candidates.add(new Candidate(
                        Candidate.Type.METRIC,
                        stat.service(),
                        String.format(Locale.ROOT, "%s on %s z=%+.1f", stat.metricName(), stat.service(), stat.z()),
                        stat.firstAnomalousMillis(),
                        stat.z(),
                        stat.service() + ":" + stat.metricName()));
            }
        }

        for (var group : presentEvidence(
                "trace store", degraded, () -> errorSpans.errorSpans(symptom.tenantId(), closure, from, to))) {
            candidates.add(new Candidate(
                    Candidate.Type.TRACE,
                    group.service(),
                    group.caller(),
                    group.caller().isEmpty()
                            ? group.errorCount() + " error spans in " + group.service() + " '" + group.spanName() + "'"
                            : group.errorCount() + " failed '" + group.spanName() + "' calls on " + group.service()
                                    + " from " + group.caller(),
                    group.firstSeenMillis(),
                    // error volume as a damped strength proxy: localization evidence
                    // corroborates, it must not outweigh strong statistical signals
                    Math.min(group.errorCount() * 0.4, 8),
                    group.service() + ":" + group.spanName()));
        }
        return candidates;
    }

    /** The attribute sets of one metric are one piece of evidence, as strong as the one that strayed furthest. */
    private static Collection<SeriesStatsSource.SeriesZ> worstPerMetric(List<SeriesStatsSource.SeriesZ> stats) {
        Map<List<String>, SeriesStatsSource.SeriesZ> worst = new LinkedHashMap<>();
        for (var stat : stats) {
            worst.merge(
                    List.of(stat.service(), stat.metricName()),
                    stat,
                    (a, b) -> Math.abs(b.z()) > Math.abs(a.z()) ? b : a);
        }
        return worst.values();
    }

    /** Saturation metrics that stayed normal on the symptom service rule out resource exhaustion. */
    private List<Evidence> negativeEvidence(Symptom symptom, long lookback, Set<String> degraded) {
        List<Evidence> negatives = new ArrayList<>();
        for (var stat : presentEvidence(
                "metric windows",
                degraded,
                () -> worstPerMetric(series.changes(
                        symptom.tenantId(),
                        Set.of(symptom.service()),
                        symptom.onsetMillis() - PRE_ONSET_SLACK_MILLIS,
                        lookback)))) {
            String name = stat.metricName().toLowerCase(Locale.ROOT);
            // ponytail: name-substring heuristic for saturation metrics, replace with metric metadata later
            boolean saturation = name.contains("cpu") || name.contains("memory") || name.contains("mem.");
            if (saturation && Math.abs(stat.z()) < NORMAL_Z_THRESHOLD) {
                negatives.add(new Evidence(
                        Evidence.Type.NEGATIVE,
                        String.format(
                                Locale.ROOT,
                                "%s normal (z=%+.1f) on %s — not resource-bound",
                                stat.metricName(),
                                stat.z(),
                                symptom.service()),
                        0,
                        symptom.service() + ":" + stat.metricName()));
            }
        }
        return negatives;
    }
}
