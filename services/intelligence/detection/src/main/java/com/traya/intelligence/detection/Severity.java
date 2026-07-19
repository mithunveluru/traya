package com.traya.intelligence.detection;

/** Severity = signal magnitude × blast radius (ARCHITECTURE §3.4). */
public final class Severity {

    private Severity() {}

    public static String of(double maxAbsZ, int affectedServices) {
        int magnitude = maxAbsZ >= 8 ? 2 : maxAbsZ >= 5 ? 1 : 0;
        int blast = affectedServices >= 3 ? 2 : affectedServices >= 2 ? 1 : 0;
        int total = magnitude + blast;
        if (total >= 3) {
            return "critical";
        }
        return switch (total) {
            case 2 -> "high";
            case 1 -> "medium";
            default -> "low";
        };
    }

    /** True when {@code candidate} outranks {@code current}. */
    public static boolean outranks(String candidate, String current) {
        return rank(candidate) > rank(current);
    }

    private static int rank(String severity) {
        return switch (severity) {
            case "critical" -> 3;
            case "high" -> 2;
            case "medium" -> 1;
            default -> 0;
        };
    }
}
