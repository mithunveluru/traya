package com.traya.intelligence.detection;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SeverityTest {

    @Test
    void severityGrowsWithMagnitudeAndBlastRadius() {
        assertThat(Severity.of(4, 1)).isEqualTo("low");
        assertThat(Severity.of(6, 1)).isEqualTo("medium");
        assertThat(Severity.of(9, 1)).isEqualTo("high");
        assertThat(Severity.of(6, 2)).isEqualTo("high");
        assertThat(Severity.of(9, 2)).isEqualTo("critical");
        assertThat(Severity.of(4, 3)).isEqualTo("high");
        assertThat(Severity.of(9, 4)).isEqualTo("critical");
    }

    @Test
    void outranksComparesTiers() {
        assertThat(Severity.outranks("high", "medium")).isTrue();
        assertThat(Severity.outranks("medium", "high")).isFalse();
        assertThat(Severity.outranks("high", "high")).isFalse();
    }
}
