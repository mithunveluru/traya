package com.traya.intelligence.correlation;

/** The detected anomaly correlation starts from; onset is the change-point, not the alert time. */
public record Symptom(String tenantId, String service, String signalName, long onsetMillis) {}
