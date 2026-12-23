package com.traya.intelligence.correlation;

import com.traya.intelligence.dependency.DependencyGraph;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The four-term scorer (ARCHITECTURE §3.3), a pure function of the symptom,
 * the candidates, and a graph view — deterministic given fixed input.
 *
 * score = w_t·Temporal(Δt) + w_g·Topological(hops) + w_s·Strength(z) + w_d·Directionality
 */
public final class CandidateScorer {

    // temporal shape: full credit just before onset, e-folding over 5 minutes
    private static final double TEMPORAL_TAU_MILLIS = 5 * 60 * 1_000;
    private static final double STRENGTH_SATURATION_Z = 8.0;
    private static final double CHANGE_NEUTRAL_STRENGTH = 0.5;
    /** Outside the dependency closure: possible, but unsupported by topology. */
    private static final double OUTSIDE_CLOSURE = 0.35;
    /** Another anomaly on the victim itself — usually an effect, not the cause. */
    private static final double SAME_SERVICE_CO_SYMPTOM = 0.35;

    private final ScoringWeights weights;

    public CandidateScorer(ScoringWeights weights) {
        this.weights = weights;
    }

    public List<ScoredCandidate> score(
            Symptom symptom, List<Candidate> candidates, DependencyGraph graph, long settleMillis) {
        // providers = what the symptom service (transitively) calls; failures flow provider → consumer
        Set<String> providers = graph.downstream(symptom.tenantId(), symptom.service(), 2);
        Set<String> consumers = graph.upstream(symptom.tenantId(), symptom.service(), 2);
        // a failed call is proof of the dependency, also where the graph has no edge for it
        Set<String> called = candidates.stream()
                .filter(c -> c.caller().equals(symptom.service()) || providers.contains(c.caller()))
                .map(Candidate::service)
                .filter(service -> !service.equals(symptom.service()))
                .collect(Collectors.toSet());
        called.addAll(providers);
        List<ScoredCandidate> scored = new ArrayList<>();
        for (Candidate candidate : candidates) {
            double temporal = temporal(symptom.onsetMillis(), candidate.timestampMillis(), settleMillis);
            double topological = topological(symptom, candidate, called, consumers);
            double strength = strength(candidate);
            double directionality = directionality(symptom, candidate, called, consumers);
            double score = weights.temporal() * temporal
                    + weights.topological() * topological
                    + weights.strength() * strength
                    + weights.directionality() * directionality;
            scored.add(new ScoredCandidate(candidate, score, evidence(candidate, symptom, temporal)));
        }
        scored.sort(Comparator.comparingDouble(ScoredCandidate::score)
                .reversed()
                // stable, deterministic tiebreak
                .thenComparing(s -> s.candidate().description()));
        return scored;
    }

    /** Rewards "just before onset", fades faster over the settle window after it, then drops to zero. */
    double temporal(long onsetMillis, long candidateMillis, long settleMillis) {
        long before = onsetMillis - candidateMillis;
        if (before >= 0) {
            return Math.exp(-before / TEMPORAL_TAU_MILLIS);
        }
        // measured changes lag the real ones by an export interval or more, so just after onset still counts
        return -before <= settleMillis ? Math.exp(2.0 * before / settleMillis) : 0.0;
    }

    /**
     * Blast-path membership, not distance from the symptom. Anything inside the
     * dependency closure could carry this failure; anything outside it is a
     * coincidence until proven otherwise.
     *
     * <p>Deliberately flat across the closure: grading by hop count would hand
     * the symptom's own service the maximum score and let a co-symptom outrank
     * the upstream cause — the direction of causality is {@link #directionality}'s
     * job, and scoring it twice buried real root causes.
     */
    double topological(Symptom symptom, Candidate candidate, Set<String> providers, Set<String> consumers) {
        boolean inClosure = candidate.service().equals(symptom.service())
                || providers.contains(candidate.service())
                || consumers.contains(candidate.service());
        return inClosure ? 1.0 : OUTSIDE_CLOSURE;
    }

    double strength(Candidate candidate) {
        if (candidate.type() == Candidate.Type.CHANGE || candidate.type() == Candidate.Type.INFRA) {
            // ponytail: changes carry no magnitude, neutral until feedback data says otherwise
            return CHANGE_NEUTRAL_STRENGTH;
        }
        return Math.min(Math.abs(candidate.strengthZ()) / STRENGTH_SATURATION_Z, 1.0);
    }

    /**
     * Can this candidate explain the symptom? Failures flow provider →
     * consumer (ARCHITECTURE §1.3: payment breaks, checkout suffers), so:
     *
     * <ul>
     *   <li>a failing <b>provider</b> is the textbook source;
     *   <li>a <b>change</b> on the symptom's own service is equally a first-class
     *       cause — a deploy is the most common self-inflicted outage;
     *   <li>another <b>anomaly</b> on the symptom's own service is usually a second
     *       face of the same failure — a co-symptom, not its cause;
     *   <li>a <b>consumer</b>'s anomaly is almost always a co-victim.
     * </ul>
     */
    double directionality(Symptom symptom, Candidate candidate, Set<String> providers, Set<String> consumers) {
        if (candidate.service().equals(symptom.service())) {
            boolean isChange = candidate.type() == Candidate.Type.CHANGE || candidate.type() == Candidate.Type.INFRA;
            return isChange ? 1.0 : SAME_SERVICE_CO_SYMPTOM;
        }
        if (providers.contains(candidate.service())) {
            return 1.0;
        }
        if (consumers.contains(candidate.service())) {
            return 0.15;
        }
        return 0.4;
    }

    private List<Evidence> evidence(Candidate candidate, Symptom symptom, double temporal) {
        double minutesFromOnset = (symptom.onsetMillis() - candidate.timestampMillis()) / 60_000.0;
        String timing = minutesFromOnset >= 0
                ? String.format("%.1f min before onset", minutesFromOnset)
                : String.format("%.1f min after onset", -minutesFromOnset);
        Evidence.Type type =
                switch (candidate.type()) {
                    case CHANGE -> Evidence.Type.CHANGE;
                    case INFRA -> Evidence.Type.INFRA;
                    case METRIC -> Evidence.Type.METRIC;
                    case TRACE -> Evidence.Type.TRACE;
                };
        return List.of(new Evidence(type, candidate.description() + " (" + timing + ")", temporal, candidate.ref()));
    }
}
