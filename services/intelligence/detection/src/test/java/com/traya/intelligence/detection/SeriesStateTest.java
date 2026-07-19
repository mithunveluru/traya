package com.traya.intelligence.detection;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class SeriesStateTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final Rule RULE = new Rule("test", "*", 4, 30_000);

    @Test
    void singleSpikeNeverFires() {
        SeriesState state = new SeriesState();
        assertThat(state.update(9, 10, T0, RULE)).isEmpty();
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.SUSPECTED);
        // back to normal before FOR elapses: reset, no incident
        assertThat(state.update(0.5, 10, T0 + 15_000, RULE)).isEmpty();
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void sustainedBreachFiresWithOnsetAtFirstBreach() {
        SeriesState state = new SeriesState();
        state.update(9, 10, T0, RULE);
        assertThat(state.update(8, 10, T0 + 15_000, RULE)).isEmpty();
        Optional<SeriesState.Transition> fired = state.update(8.5, 10, T0 + 31_000, RULE);
        assertThat(fired).containsInstanceOf(SeriesState.Transition.Fired.class);
        SeriesState.Transition.Fired transition = (SeriesState.Transition.Fired) fired.orElseThrow();
        // the change point, not the alert time (ADR-7)
        assertThat(transition.onsetMillis()).isEqualTo(T0);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.FIRING);
    }

    @Test
    void recoveryEmitsTransitionAndResets() {
        SeriesState state = new SeriesState();
        state.update(9, 10, T0, RULE);
        state.update(9, 10, T0 + 31_000, RULE);
        assertThat(state.update(0.2, 10, T0 + 60_000, RULE)).containsInstanceOf(SeriesState.Transition.Recovered.class);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void ewmaTrendFiresWithoutZBreach() {
        SeriesState state = new SeriesState();
        long now = T0;
        // settle both ewmas on a calm baseline
        for (int i = 0; i < 60; i++) {
            assertThat(state.update(0.5, 100, now, RULE)).isEmpty();
            now += 15_000;
        }
        // creeping degradation: values triple but z stays under threshold
        Optional<SeriesState.Transition> fired = Optional.empty();
        for (int i = 0; i < 20 && fired.isEmpty(); i++) {
            fired = state.update(2.0, 300, now, RULE);
            now += 15_000;
        }
        assertThat(fired).containsInstanceOf(SeriesState.Transition.Fired.class);
        assertThat(((SeriesState.Transition.Fired) fired.orElseThrow()).reason())
                .isEqualTo("ewma-trend");
    }

    @Test
    void persistentElevationStopsFiringEventually() {
        SeriesState state = new SeriesState();
        long now = T0;
        state.update(9, 10, now, RULE);
        now += 31_000;
        state.update(9, 10, now, RULE);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.FIRING);
        // 30+ minutes of continuous elevation: the world changed, re-baseline
        now += SeriesState.MAX_FIRING_MILLIS + 1;
        state.update(9, 10, now, RULE);
        assertThat(state.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }
}
