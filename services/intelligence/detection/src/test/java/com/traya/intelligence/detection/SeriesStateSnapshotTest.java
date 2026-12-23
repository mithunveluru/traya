package com.traya.intelligence.detection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The state machine has to survive leaving its process, or a handoff loses the FOR window. */
class SeriesStateSnapshotTest {

    private static final Rule RULE = new Rule("latency-spike", "*duration*", 4, 60_000);

    @Test
    void aPendingSustainWindowSurvivesRestoreAndFiresWithItsOriginalOnset() {
        long onset = 1_737_045_600_000L;
        SeriesState before = new SeriesState();
        before.update(9.0, 500, onset, RULE);
        assertThat(before.phase()).isEqualTo(SeriesState.Phase.SUSPECTED);

        SeriesState after = SeriesState.restore(before.snapshot());
        Optional<SeriesState.Transition> transition = after.update(9.0, 500, onset + RULE.forMillis(), RULE);

        assertThat(transition).containsInstanceOf(SeriesState.Transition.Fired.class);
        SeriesState.Transition.Fired fired = (SeriesState.Transition.Fired) transition.orElseThrow();
        assertThat(fired.onsetMillis()).isEqualTo(onset);
        assertThat(after.phase()).isEqualTo(SeriesState.Phase.FIRING);
    }

    @Test
    void restoreCarriesEveryFieldOfTheMachine() {
        SeriesState state = new SeriesState();
        state.update(9.0, 500, 1_000, RULE);
        state.update(9.0, 520, 2_000, RULE);

        SeriesState.Snapshot snapshot = state.snapshot();
        SeriesState restored = SeriesState.restore(snapshot);

        assertThat(restored.snapshot()).isEqualTo(snapshot);
    }

    @Test
    void aRestoredFiringSeriesStillReportsItsRecovery() {
        SeriesState firing = new SeriesState();
        firing.update(9.0, 500, 0, RULE);
        firing.update(9.0, 500, RULE.forMillis(), RULE);
        assertThat(firing.phase()).isEqualTo(SeriesState.Phase.FIRING);

        SeriesState after = SeriesState.restore(firing.snapshot());
        Optional<SeriesState.Transition> transition = after.update(0.1, 500, RULE.forMillis() + 1_000, RULE);

        assertThat(transition).containsInstanceOf(SeriesState.Transition.Recovered.class);
        assertThat(after.phase()).isEqualTo(SeriesState.Phase.NORMAL);
    }

    @Test
    void aFreshMachineSnapshotsAsNormal() {
        assertThat(new SeriesState().snapshot()).isEqualTo(new SeriesState.Snapshot(SeriesState.Phase.NORMAL, 0, 0, 0));
    }

    @Test
    void restoreRejectsMissingState() {
        assertThatThrownBy(() -> SeriesState.restore(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new SeriesState.Snapshot(null, 0, 0, 0)).isInstanceOf(NullPointerException.class);
    }
}
