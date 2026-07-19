package com.traya.intelligence.rca;

import com.traya.intelligence.correlation.CorrelationResult;

/**
 * Turns scored candidates into the human-facing conclusion (ARCHITECTURE
 * §3.6). In-process module boundary; the documented split-point if RCA ever
 * needs its own runtime (ADR-2).
 */
public interface RootCauseRanker {

    RcaResult rank(CorrelationResult correlation);
}
