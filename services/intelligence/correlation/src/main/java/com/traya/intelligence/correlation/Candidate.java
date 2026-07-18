package com.traya.intelligence.correlation;

/**
 * A hypothesized cause. Strength is |z| for metric candidates; changes carry
 * no magnitude and get a neutral strength at scoring time.
 */
public record Candidate(
        Type type, String service, String description, long timestampMillis, double strengthZ, String ref) {

    public enum Type {
        CHANGE,
        INFRA,
        METRIC,
        TRACE
    }
}
