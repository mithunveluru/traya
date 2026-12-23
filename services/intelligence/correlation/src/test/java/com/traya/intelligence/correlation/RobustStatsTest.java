package com.traya.intelligence.correlation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

import org.junit.jupiter.api.Test;

class RobustStatsTest {

    @Test
    void medianOfOddAndEven() {
        assertThat(RobustStats.median(new double[] {3, 1, 2})).isEqualTo(2);
        assertThat(RobustStats.median(new double[] {4, 1, 2, 3})).isEqualTo(2.5);
    }

    @Test
    void madResistsOutliers() {
        // one wild outlier barely moves MAD, unlike stddev
        assertThat(RobustStats.mad(new double[] {10, 10, 11, 9, 10, 1000})).isCloseTo(0.5, offset(0.01));
    }

    @Test
    void robustZFlagsSpikeAgainstStableBaseline() {
        double[] baseline = {10, 10.5, 9.5, 10, 10.2, 9.8, 10.1, 9.9};
        assertThat(RobustStats.robustZ(30, baseline)).isGreaterThan(5);
        assertThat(Math.abs(RobustStats.robustZ(10.1, baseline))).isLessThan(1.5);
    }

    @Test
    void constantBaselineDoesNotDivideByZero() {
        double[] constant = {5, 5, 5, 5};
        assertThat(RobustStats.robustZ(5, constant)).isEqualTo(0);
        assertThat(RobustStats.robustZ(6, constant)).isGreaterThan(3);
    }

    @Test
    void aSmallMoveOnASteadySeriesIsNotAnomalous() {
        double[] steady = {100, 100, 100, 100, 100, 100, 100, 100, 100, 100};
        assertThat(RobustStats.robustZ(105, steady)).isLessThan(2);
        assertThat(RobustStats.robustZ(200, steady)).isGreaterThan(6);
    }

    @Test
    void aSeriesThatOftenBurstsIsNotAnomalousWhenItBurstsAgain() {
        double[] bursty = new double[100];
        java.util.Arrays.setAll(bursty, i -> i % 10 == 0 ? 50 : 10 + i % 3 * 0.1);
        assertThat(RobustStats.robustZ(50, bursty)).isLessThan(4);
    }

    @Test
    void aMoveOffAnAllZeroBaselineIsBounded() {
        assertThat(RobustStats.robustZ(1, new double[20])).isEqualTo(100);
        assertThat(RobustStats.robustZ(0, new double[20])).isZero();
    }

    @Test
    void findsWhereTheLevelShifts() {
        assertThat(RobustStats.changePoint(new double[] {5, 6, 5, 6, 40, 41, 40}))
                .isEqualTo(4);
        assertThat(RobustStats.changePoint(new double[] {5, 5, 5})).isZero();
    }
}
