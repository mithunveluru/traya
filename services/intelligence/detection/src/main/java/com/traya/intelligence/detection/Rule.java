package com.traya.intelligence.detection;

import java.util.regex.Pattern;

/** One human-authored detection rule: fire when |z| ≥ threshold sustained FOR the window. */
public record Rule(String name, String metricGlob, double zThreshold, long forMillis) {

    public Rule {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("rule name is required");
        }
        if (zThreshold <= 0 || forMillis < 0) {
            throw new IllegalArgumentException("rule " + name + ": z must be > 0 and for >= 0");
        }
    }

    public boolean matches(String metricName) {
        return globPattern().matcher(metricName).matches();
    }

    private Pattern globPattern() {
        StringBuilder regex = new StringBuilder();
        for (String part : metricGlob.split("\\*", -1)) {
            regex.append(Pattern.quote(part)).append(".*");
        }
        regex.setLength(regex.length() - 2);
        return Pattern.compile(regex.toString());
    }
}
