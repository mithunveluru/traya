package com.traya.intelligence.detection;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.function.DoubleUnaryOperator;
import org.junit.jupiter.api.Test;

class SeriesStateTest {

    private static final long T0 = 1_700_000_000_000L;
    // the value is its own z
    private static final DoubleUnaryOperator Z = value -> value;
    private static final Rule RULE = new Rule("test", "*", 4, 30_000, Rule.Direction.UP);

    @Test
    void singleSpikeNeverFires() {
        SeriesState state = new SeriesState();
        assertThat(state.update(9, Z, T0, RULE)).isEmpty();
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.SUSPECTED);
        // back to normal before FOR elapses: reset, no incident
        assertThat(state.update(0.5, Z, T0 + 15_000, RULE)).isEmpty();
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void sustainedBreachFiresWithOnsetAtFirstBreach() {
        SeriesState state = new SeriesState();
        state.update(9, Z, T0, RULE);
        assertThat(state.update(8, Z, T0 + 15_000, RULE)).isEmpty();
        Optional<SeriesState.Transition> fired = state.update(8.5, Z, T0 + 31_000, RULE);
        assertThat(fired).containsInstanceOf(SeriesState.Transition.Fired.class);
        SeriesState.Transition.Fired transition = (SeriesState.Transition.Fired) fired.orElseThrow();
        // the change point, not the alert time (ADR-7)
        assertThat(transition.onsetMillis()).isEqualTo(T0);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.FIRING);
    }

    @Test
    void recoveryEmitsTransitionAndResets() {
        SeriesState state = new SeriesState();
        state.update(9, Z, T0, RULE);
        state.update(9, Z, T0 + 31_000, RULE);
        assertThat(state.update(0.2, Z, T0 + 60_000, RULE)).containsInstanceOf(SeriesState.Transition.Recovered.class);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void aFaultDoesNotEndBecauseTheSlidingBaselineAbsorbedIt() {
        DoubleUnaryOperator absorbed = value -> 0;
        SeriesState state = new SeriesState();
        state.update(9, Z, T0, RULE);
        assertThat(state.update(9, absorbed, T0 + 31_000, RULE)).containsInstanceOf(SeriesState.Transition.Fired.class);
        assertThat(state.update(9, absorbed, T0 + 5 * 60_000, RULE)).isEmpty();
        assertThat(state.update(1, absorbed, T0 + 6 * 60_000, RULE))
                .containsInstanceOf(SeriesState.Transition.Recovered.class);
    }

    @Test
    void aMoveInTheHarmlessDirectionIsNotABreach() {
        SeriesState state = new SeriesState();
        state.update(-50, Z, T0, RULE);
        assertThat(state.update(-50, Z, T0 + 31_000, RULE)).isEmpty();
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void eitherDirectionCountsWhenTheRuleSaysSo() {
        Rule both = new Rule("test", "*", 4, 30_000, Rule.Direction.BOTH);
        SeriesState state = new SeriesState();
        state.update(-50, Z, T0, both);
        assertThat(state.update(-50, Z, T0 + 31_000, both)).containsInstanceOf(SeriesState.Transition.Fired.class);
    }

    @Test
    void persistentElevationStopsFiringEventually() {
        SeriesState state = new SeriesState();
        long now = T0;
        state.update(9, Z, now, RULE);
        now += 31_000;
        state.update(9, Z, now, RULE);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.FIRING);
        // 30+ minutes of continuous elevation: the world changed, re-baseline
        now += SeriesState.MAX_FIRING_MILLIS + 1;
        assertThat(state.update(9, Z, now, RULE)).containsInstanceOf(SeriesState.Transition.Recovered.class);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }
}
