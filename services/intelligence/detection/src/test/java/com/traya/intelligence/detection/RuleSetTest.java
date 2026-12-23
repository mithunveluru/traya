package com.traya.intelligence.detection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RuleSetTest {

    private static final String YAML =
            """
            rules:
              - name: latency-spike
                metric: "*duration*"
                worse: up
                z: 4
                for: 60s
              - name: statistical-default
                metric: "*"
                z: 6
                for: 2m
            """;

    @Test
    void parsesRulesAndDurations() {
        RuleSet rules = RuleSet.parse(YAML);
        assertThat(rules.rules()).hasSize(2);
        assertThat(rules.rules().get(0).forMillis()).isEqualTo(60_000);
        assertThat(rules.rules().get(1).forMillis()).isEqualTo(120_000);
        assertThat(rules.rules().get(0).worse()).isEqualTo(Rule.Direction.UP);
        assertThat(rules.rules().get(1).worse()).isEqualTo(Rule.Direction.BOTH);
    }

    @Test
    void firstMatchWinsAndGlobsMatchAnywhere() {
        RuleSet rules = RuleSet.parse(YAML);
        assertThat(rules.match("http.server.duration.p99").orElseThrow().name()).isEqualTo("latency-spike");
        assertThat(rules.match("db.pool.pending").orElseThrow().name()).isEqualTo("statistical-default");
    }

    @Test
    void aRuleMayNameSeveralGlobs() {
        Rule rule = new Rule("left", "*disk*free, *disk*free_*", 6, 0, Rule.Direction.DOWN);

        assertThat(rule.matches("system.disk.free")).isTrue();
        assertThat(rule.matches("disk_free_bytes")).isTrue();
        assertThat(rule.matches("disk.freeze")).isFalse();
    }

    @Test
    void theCountOfAHistogramIsTakenByTheRuleForThemWhateverItsName() {
        RuleSet rules = RuleSet.parse(
                """
                rules:
                  - name: traffic
                    metric: "*duration*.count"
                    histogram-counts: true
                    z: 6
                  - name: other
                    metric: "*"
                    z: 6
                """);

        assertThat(rules.match("body.size.count", true).orElseThrow().name()).isEqualTo("traffic");
        assertThat(rules.match("body.size.count").orElseThrow().name()).isEqualTo("other");
        assertThat(rules.match("http.duration.count").orElseThrow().name()).isEqualTo("traffic");
    }

    @Test
    void rejectsMalformedInput() {
        assertThatThrownBy(() -> RuleSet.parse("nothing: here")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuleSet.parseDuration("soon")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Rule("bad", "*", -1, 0, Rule.Direction.UP))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
