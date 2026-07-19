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
    }

    @Test
    void firstMatchWinsAndGlobsMatchAnywhere() {
        RuleSet rules = RuleSet.parse(YAML);
        assertThat(rules.match("http.server.duration.p99").orElseThrow().name()).isEqualTo("latency-spike");
        assertThat(rules.match("db.pool.pending").orElseThrow().name()).isEqualTo("statistical-default");
    }

    @Test
    void rejectsMalformedInput() {
        assertThatThrownBy(() -> RuleSet.parse("nothing: here")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuleSet.parseDuration("soon")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Rule("bad", "*", -1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
