package com.traya.intelligence.detection;

import java.util.Objects;
import java.util.Optional;

/**
 * Per-series detector state machine: NORMAL → SUSPECTED (breach seen, FOR
 * clause pending) → FIRING. A single spike never fires; onset is the first
 * breach observation (the change point), not the moment FOR is satisfied.
 *
 * <p>The machine is a value that survives its process: {@link #snapshot()}
 * and {@link #restore(Snapshot)} let a {@link SeriesStateStore} carry a
 * pending FOR window across a restart or a scheduler handoff.
 */
public final class SeriesState {

    /** EWMA trend: fast/slow divergence catches degradation that creeps under the z threshold. */
    static final double TREND_RATIO = 1.5;

    private static final double FAST_ALPHA = 0.3;
    private static final double SLOW_ALPHA = 0.05;
    // ponytail: persistent elevation means the world changed, not an anomaly —
    // stop firing and let the sliding baseline absorb it; real seasonality
    // models need clickhouse rollups (future evolution)
    static final long MAX_FIRING_MILLIS = 30 * 60 * 1_000;

    public enum Phase {
        NORMAL,
        SUSPECTED,
        FIRING
    }

    public sealed interface Transition {
        record Fired(long onsetMillis, double z, String reason) implements Transition {}

        record Recovered() implements Transition {}
    }

    /** The whole machine as data, so detector progress can outlive the evaluating process. */
    public record Snapshot(Phase phase, long firstBreachMillis, double ewmaFast, double ewmaSlow) {

        public Snapshot {
            Objects.requireNonNull(phase, "phase");
        }
    }

    private Phase phase = Phase.NORMAL;
    private long firstBreachMillis;
    private double ewmaFast;
    private double ewmaSlow;

    public SeriesState() {}

    public static SeriesState restore(Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        SeriesState state = new SeriesState();
        state.phase = snapshot.phase();
        state.firstBreachMillis = snapshot.firstBreachMillis();
        state.ewmaFast = snapshot.ewmaFast();
        state.ewmaSlow = snapshot.ewmaSlow();
        return state;
    }

    public Snapshot snapshot() {
        return new Snapshot(phase, firstBreachMillis, ewmaFast, ewmaSlow);
    }

    public Phase phase() {
        return phase;
    }

    public Optional<Transition> update(double z, double recentMedian, long nowMillis, Rule rule) {
        ewmaFast = ewmaFast == 0 ? recentMedian : FAST_ALPHA * recentMedian + (1 - FAST_ALPHA) * ewmaFast;
        ewmaSlow = ewmaSlow == 0 ? recentMedian : SLOW_ALPHA * recentMedian + (1 - SLOW_ALPHA) * ewmaSlow;

        boolean zBreach = Math.abs(z) >= rule.zThreshold();
        boolean trendBreach = ewmaSlow > 0 && ewmaFast / ewmaSlow >= TREND_RATIO;
        boolean breach = zBreach || trendBreach;

        switch (phase) {
            case NORMAL -> {
                if (breach) {
                    phase = Phase.SUSPECTED;
                    firstBreachMillis = nowMillis;
                }
            }
            case SUSPECTED -> {
                if (!breach) {
                    phase = Phase.NORMAL;
                } else if (nowMillis - firstBreachMillis >= rule.forMillis()) {
                    phase = Phase.FIRING;
                    return Optional.of(new Transition.Fired(
                            firstBreachMillis, z, zBreach ? "z>=" + rule.zThreshold() : "ewma-trend"));
                }
            }
            case FIRING -> {
                if (!breach) {
                    phase = Phase.NORMAL;
                    return Optional.of(new Transition.Recovered());
                }
                if (nowMillis - firstBreachMillis >= MAX_FIRING_MILLIS) {
                    phase = Phase.NORMAL;
                }
            }
            default -> throw new IllegalStateException("unknown phase " + phase);
        }
        return Optional.empty();
    }
}
