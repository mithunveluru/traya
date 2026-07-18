package com.traya.intelligence.correlation;

import java.util.List;

public record ScoredCandidate(Candidate candidate, double score, List<Evidence> evidence) {}
