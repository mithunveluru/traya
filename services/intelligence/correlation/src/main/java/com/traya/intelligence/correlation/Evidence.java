package com.traya.intelligence.correlation;

/** One inspectable receipt; NEGATIVE evidence rules hypotheses out and is first-class. */
public record Evidence(Type type, String description, double weight, String ref) {

    public enum Type {
        CHANGE,
        METRIC,
        TRACE,
        INFRA,
        NEGATIVE
    }
}
