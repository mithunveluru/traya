package com.traya.intelligence.correlation;

/**
 * A hypothesized cause. Strength is |z| for metric candidates; changes carry
 * no magnitude and get a neutral strength at scoring time.
 * {@code caller} is set when the evidence is calls to {@code service} that failed.
 */
public record Candidate(
        Type type,
        String service,
        String caller,
        String description,
        long timestampMillis,
        double strengthZ,
        String ref) {

    public Candidate(
            Type type, String service, String description, long timestampMillis, double strengthZ, String ref) {
        this(type, service, "", description, timestampMillis, strengthZ, ref);
    }

    public enum Type {
        CHANGE,
        INFRA,
        METRIC,
        TRACE
    }
}
