package com.traya.intelligence.rca;

import com.traya.intelligence.correlation.CorrelationResult;
import com.traya.intelligence.correlation.ScoredCandidate;
import java.util.ArrayList;
import java.util.List;

/**
 * Normalized ranking with a separation factor: a dominant #1 earns high
 * confidence, a tight race is reported as competing hypotheses instead of
 * false certainty (ARCHITECTURE §3.6). The formula is versioned; the
 * rca_feedback corpus calibrates it over time (future evolution, ADR-6).
 */
public final class HeuristicRanker implements RootCauseRanker {

    public static final String ENGINE_VERSION = "rca-1.0.0";

    /** Top two within this relative gap ⇒ competing hypotheses. */
    static final double COMPETING_SEPARATION = 0.15;

    @Override
    public RcaResult rank(CorrelationResult correlation) {
        List<ScoredCandidate> scored = correlation.candidates();
        if (scored.isEmpty()) {
            return new RcaResult(
                    ENGINE_VERSION,
                    "no hypothesis",
                    0,
                    "None",
                    false,
                    List.of(),
                    correlation.negativeEvidence(),
                    correlation.degradedSources());
        }
        double top = scored.get(0).score();
        // candidates on the top candidate's own service corroborate one hypothesis
        // family; the true rival is the best candidate blaming a DIFFERENT service
        double rival = scored.stream()
                .filter(c -> !c.candidate()
                        .service()
                        .equals(scored.get(0).candidate().service()))
                .mapToDouble(ScoredCandidate::score)
                .max()
                .orElse(0);
        double separation = top == 0 ? 0 : 1 - (rival / top);
        boolean competing = rival > 0 && separation < COMPETING_SEPARATION;

        double confidence = clamp(top * (0.55 + 0.45 * separation));
        List<RcaResult.RankedCandidate> ranked = new ArrayList<>();
        for (ScoredCandidate candidate : scored) {
            ranked.add(new RcaResult.RankedCandidate(candidate, top == 0 ? 0 : candidate.score() / top));
        }
        return new RcaResult(
                ENGINE_VERSION,
                scored.get(0).candidate().description(),
                round(confidence),
                label(confidence, competing),
                competing,
                ranked,
                correlation.negativeEvidence(),
                correlation.degradedSources());
    }

    private static String label(double confidence, boolean competing) {
        if (competing) {
            return "Competing";
        }
        if (confidence >= 0.7) {
            return "High";
        }
        return confidence >= 0.45 ? "Medium" : "Low";
    }

    private static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
