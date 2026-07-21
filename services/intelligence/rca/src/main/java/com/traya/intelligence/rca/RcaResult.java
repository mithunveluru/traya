package com.traya.intelligence.rca;

import com.traya.intelligence.correlation.Evidence;
import com.traya.intelligence.correlation.ScoredCandidate;
import java.util.List;

/**
 * The conclusion with its receipts. Confidence is an honest heuristic score
 * framed as a label (ADR-6) — never a probability.
 */
public record RcaResult(
        String engineVersion,
        String topHypothesis,
        double confidence,
        String confidenceLabel,
        boolean competingHypotheses,
        List<RankedCandidate> candidates,
        List<Evidence> negativeEvidence,
        List<String> degradedSources) {

    public record RankedCandidate(ScoredCandidate scored, double normalizedScore) {}
}
