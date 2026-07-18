package com.traya.intelligence.correlation;

import com.traya.intelligence.dependency.DependencyGraph;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * The four-term scorer (ARCHITECTURE §3.3), a pure function of the symptom,
 * the candidates, and a graph view — deterministic given fixed input.
 *
 * score = w_t·Temporal(Δt) + w_g·Topological(hops) + w_s·Strength(z) + w_d·Directionality
 */
public final class CandidateScorer {

    // temporal shape: full credit just before onset, e-folding over 5 minutes
    private static final double TEMPORAL_TAU_MILLIS = 5 * 60 * 1_000;
    private static final double AFTER_ONSET_SCORE = 0.1;
    private static final double STRENGTH_SATURATION_Z = 8.0;
    private static final double CHANGE_NEUTRAL_STRENGTH = 0.5;

    private final ScoringWeights weights;

    public CandidateScorer(ScoringWeights weights) {
        this.weights = weights;
    }

    public List<ScoredCandidate> score(
            Symptom symptom, List<Candidate> candidates, DependencyGraph graph, long settleMillis) {
        Set<String> upstream = graph.upstream(symptom.tenantId(), symptom.service(), 2);
        Set<String> downstream = graph.downstream(symptom.tenantId(), symptom.service(), 2);
        List<ScoredCandidate> scored = new ArrayList<>();
        for (Candidate candidate : candidates) {
            double temporal = temporal(symptom.onsetMillis(), candidate.timestampMillis(), settleMillis);
            double topological = topological(symptom, candidate, upstream, downstream);
            double strength = strength(candidate);
            double directionality = directionality(symptom, candidate, upstream, downstream);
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

    /** Rewards "just before onset", tolerates the settle window after it, then drops to zero. */
    double temporal(long onsetMillis, long candidateMillis, long settleMillis) {
        long before = onsetMillis - candidateMillis;
        if (before >= 0) {
            return Math.exp(-before / TEMPORAL_TAU_MILLIS);
        }
        return -before <= settleMillis ? AFTER_ONSET_SCORE : 0.0;
    }

    double topological(Symptom symptom, Candidate candidate, Set<String> upstream, Set<String> downstream) {
        return 1.0 / (1 + hops(symptom, candidate, upstream, downstream));
    }

    double strength(Candidate candidate) {
        if (candidate.type() == Candidate.Type.CHANGE || candidate.type() == Candidate.Type.INFRA) {
            // ponytail: changes carry no magnitude, neutral until feedback data says otherwise
            return CHANGE_NEUTRAL_STRENGTH;
        }
        return Math.min(Math.abs(candidate.strengthZ()) / STRENGTH_SATURATION_Z, 1.0);
    }

    /** Upstream = plausible source; downstream = likely victim (ARCHITECTURE §3.3). */
    double directionality(Symptom symptom, Candidate candidate, Set<String> upstream, Set<String> downstream) {
        if (candidate.service().equals(symptom.service())) {
            return 0.8;
        }
        if (upstream.contains(candidate.service())) {
            return 1.0;
        }
        if (downstream.contains(candidate.service())) {
            return 0.2;
        }
        return 0.4;
    }

    private int hops(Symptom symptom, Candidate candidate, Set<String> upstream, Set<String> downstream) {
        if (candidate.service().equals(symptom.service())) {
            return 0;
        }
        // 2-hop closure: known neighbors count as one topological step, strangers as three
        return upstream.contains(candidate.service()) || downstream.contains(candidate.service()) ? 1 : 3;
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
