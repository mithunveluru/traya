package com.traya.intelligence.detection;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.Yaml;

/** Parses the human-authored YAML rules; first matching rule wins, order is intent. */
public final class RuleSet {

    private static final Pattern DURATION = Pattern.compile("(\\d+)([sm])");

    private final List<Rule> rules;

    public RuleSet(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    public static RuleSet parse(String yaml) {
        Map<String, Object> root = new Yaml().load(yaml);
        if (root == null || !(root.get("rules") instanceof List<?> entries)) {
            throw new IllegalArgumentException("rules yaml must contain a top-level 'rules' list");
        }
        List<Rule> rules = new ArrayList<>();
        for (Object entry : entries) {
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) entry;
            rules.add(new Rule(
                    (String) rule.get("name"),
                    (String) rule.getOrDefault("metric", "*"),
                    ((Number) rule.get("z")).doubleValue(),
                    parseDuration(String.valueOf(rule.getOrDefault("for", "60s"))),
                    Rule.Direction.valueOf(
                            String.valueOf(rule.getOrDefault("worse", "both")).toUpperCase(Locale.ROOT)),
                    Boolean.TRUE.equals(rule.get("histogram-counts"))));
        }
        return new RuleSet(rules);
    }

    public Optional<Rule> match(String metricName) {
        return match(metricName, false);
    }

    /** {@code histogramCount} is whether the metric is known to be how often a histogram was recorded. */
    public Optional<Rule> match(String metricName, boolean histogramCount) {
        return rules.stream()
                .filter(rule -> histogramCount && rule.histogramCounts() || rule.matches(metricName))
                .findFirst();
    }

    public List<Rule> rules() {
        return rules;
    }

    static long parseDuration(String value) {
        Matcher matcher = DURATION.matcher(value.strip());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("duration must look like 60s or 5m, got: " + value);
        }
        long amount = Long.parseLong(matcher.group(1));
        return "m".equals(matcher.group(2)) ? amount * 60_000 : amount * 1_000;
    }
}
