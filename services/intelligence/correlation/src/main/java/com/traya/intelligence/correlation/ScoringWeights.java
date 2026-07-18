package com.traya.intelligence.correlation;

/** The four-term weights (ARCHITECTURE §3.3). Config, not code — bound from application.yml. */
public record ScoringWeights(double temporal, double topological, double strength, double directionality) {

    public static final ScoringWeights DEFAULT = new ScoringWeights(0.35, 0.25, 0.20, 0.20);
}
