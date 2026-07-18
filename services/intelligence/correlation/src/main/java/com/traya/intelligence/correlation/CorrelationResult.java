package com.traya.intelligence.correlation;

import java.util.List;

/** Ranked hypotheses for one symptom, with the window actually used and global negative evidence. */
public record CorrelationResult(
        Symptom symptom, long lookbackMillis, List<ScoredCandidate> candidates, List<Evidence> negativeEvidence) {}
