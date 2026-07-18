package com.traya.intelligence.correlation;

/**
 * Symptom in, ranked evidence-backed hypotheses out (ARCHITECTURE §3.3).
 * In-process module boundary today, service boundary if ever split (ADR-2).
 */
public interface CorrelationEngine {

    CorrelationResult correlate(Symptom symptom);
}
