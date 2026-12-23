package com.traya.intelligence.detection;

import java.util.Optional;
import java.util.function.DoubleUnaryOperator;

/**
 * Per-series detector state machine: NORMAL → SUSPECTED (breach seen, FOR
 * clause pending) → FIRING. A single spike never fires; onset is the first
 * breach observation (the change point), not the moment FOR is satisfied.
 */
public final class SeriesState {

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

    private Phase phase = Phase.NORMAL;
    private long firstBreachMillis;
    private DoubleUnaryOperator baselineBeforeBreach;
    private Transition.Fired fired;

    public Phase phase() {
        return phase;
    }

    /** The breach that is firing, as it was first reported; null unless {@link Phase#FIRING}. */
    public Transition.Fired fired() {
        return fired;
    }

    /**
     * While a breach lasts it is judged by the baseline from before it: the sliding one soon
     * contains the fault and would call it normal.
     */
    public Optional<Transition> update(double value, DoubleUnaryOperator baselineZ, long nowMillis, Rule rule) {
        double z = (phase == Phase.NORMAL ? baselineZ : baselineBeforeBreach).applyAsDouble(value);
        boolean breach = rule.breachedBy(z);

        switch (phase) {
            case NORMAL -> {
                if (breach) {
                    phase = Phase.SUSPECTED;
                    firstBreachMillis = nowMillis;
                    baselineBeforeBreach = baselineZ;
                }
            }
            case SUSPECTED -> {
                if (!breach) {
                    phase = Phase.NORMAL;
                } else if (nowMillis - firstBreachMillis >= rule.forMillis()) {
                    phase = Phase.FIRING;
                    fired = new Transition.Fired(firstBreachMillis, z, "|z|>=" + rule.zThreshold());
                    return Optional.of(fired);
                }
            }
            case FIRING -> {
                if (!breach || nowMillis - firstBreachMillis >= MAX_FIRING_MILLIS) {
                    phase = Phase.NORMAL;
                    fired = null;
                    return Optional.of(new Transition.Recovered());
                }
            }
            default -> throw new IllegalStateException("unknown phase " + phase);
        }
        return Optional.empty();
    }
}
