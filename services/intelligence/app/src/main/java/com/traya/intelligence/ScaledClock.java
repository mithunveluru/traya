package com.traya.intelligence;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/** Runs from a simulated start at a multiple of real time, for replaying recorded telemetry. */
final class ScaledClock extends Clock {

    private final Clock real;
    private final long realStartMillis;
    private final long simStartMillis;
    private final double speed;

    ScaledClock(Clock real, long realStartMillis, long simStartMillis, double speed) {
        this.real = real;
        this.realStartMillis = realStartMillis;
        this.simStartMillis = simStartMillis;
        this.speed = speed;
    }

    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(simStartMillis + Math.round((real.millis() - realStartMillis) * speed));
    }

    @Override
    public ZoneId getZone() {
        return real.getZone();
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new ScaledClock(real.withZone(zone), realStartMillis, simStartMillis, speed);
    }
}
