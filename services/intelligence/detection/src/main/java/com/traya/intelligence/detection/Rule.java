package com.traya.intelligence.detection;

import java.util.regex.Pattern;

/**
 * One human-authored detection rule: fire when z passes the threshold, in the harmful direction, FOR the window.
 *
 * @param metricGlob one or more globs with commas between them, any of which may match
 * @param histogramCounts also judges how often any histogram was recorded, whatever its name
 */
public record Rule(
        String name, String metricGlob, double zThreshold, long forMillis, Direction worse, boolean histogramCounts) {

    /** Which way a value moves when things get worse. */
    public enum Direction {
        UP,
        DOWN,
        BOTH
    }

    public Rule {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("rule name is required");
        }
        if (zThreshold <= 0 || forMillis < 0) {
            throw new IllegalArgumentException("rule " + name + ": z must be > 0 and for >= 0");
        }
    }

    public Rule(String name, String metricGlob, double zThreshold, long forMillis, Direction worse) {
        this(name, metricGlob, zThreshold, forMillis, worse, false);
    }

    public boolean breachedBy(double z) {
        return switch (worse) {
            case UP -> z >= zThreshold;
            case DOWN -> z <= -zThreshold;
            case BOTH -> Math.abs(z) >= zThreshold;
        };
    }

    public boolean matches(String metricName) {
        return globPattern().matcher(metricName).matches();
    }

    private Pattern globPattern() {
        StringBuilder regex = new StringBuilder();
        for (String glob : metricGlob.split(",\\s*")) {
            for (String part : glob.split("\\*", -1)) {
                regex.append(Pattern.quote(part)).append(".*");
            }
            regex.setLength(regex.length() - 2);
            regex.append('|');
        }
        regex.setLength(regex.length() - 1);
        return Pattern.compile(regex.toString());
    }
}
