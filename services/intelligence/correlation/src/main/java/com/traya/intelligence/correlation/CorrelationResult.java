package com.traya.intelligence.correlation;

import java.util.List;

/**
 * Ranked hypotheses for one symptom, with the window actually used, global
 * negative evidence, and the names of any evidence sources that were
 * unavailable — an honest conclusion must say what it could not see.
 */
public record CorrelationResult(
        Symptom symptom,
        long lookbackMillis,
        List<ScoredCandidate> candidates,
        List<Evidence> negativeEvidence,
        List<String> degradedSources) {}
