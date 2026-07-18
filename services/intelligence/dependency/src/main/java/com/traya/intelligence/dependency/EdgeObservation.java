package com.traya.intelligence.dependency;

/** One observed caller→callee interaction, extracted from a trace. */
public record EdgeObservation(
        String tenantId, String caller, String callee, long timestampMillis, double latencyMs, boolean error) {}
