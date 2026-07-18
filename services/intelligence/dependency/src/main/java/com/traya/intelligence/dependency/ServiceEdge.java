package com.traya.intelligence.dependency;

/** Aggregated edge state: decayed call weight, rolling error rate, latency, and health [0,1]. */
public record ServiceEdge(
        String caller,
        String callee,
        double weight,
        double errorRate,
        double latencyEwmaMs,
        double health,
        long lastSeenMillis) {}
