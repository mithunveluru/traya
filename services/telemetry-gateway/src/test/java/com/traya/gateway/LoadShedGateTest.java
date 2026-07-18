package com.traya.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class LoadShedGateTest {

    private LoadShedGate gate(int budget) {
        return new LoadShedGate(new GatewayProperties("", budget, 0), new SimpleMeterRegistry());
    }

    @Test
    void logsShedFirstThenMetricsThenTraces() {
        LoadShedGate gate = gate(10);
        // fill to the log threshold (60% of 10)
        for (int i = 0; i < 6; i++) {
            assertThat(gate.tryAcquire(SignalType.TRACE)).isTrue();
        }
        assertThat(gate.tryAcquire(SignalType.LOG)).isFalse();
        assertThat(gate.tryAcquire(SignalType.METRIC)).isTrue();
        assertThat(gate.tryAcquire(SignalType.METRIC)).isTrue();
        // at 80% metrics shed too, traces still pass
        assertThat(gate.tryAcquire(SignalType.METRIC)).isFalse();
        assertThat(gate.tryAcquire(SignalType.TRACE)).isTrue();
        assertThat(gate.tryAcquire(SignalType.TRACE)).isTrue();
        // budget exhausted, everything sheds
        assertThat(gate.tryAcquire(SignalType.TRACE)).isFalse();
    }

    @Test
    void releaseRestoresCapacity() {
        LoadShedGate gate = gate(10);
        for (int i = 0; i < 10; i++) {
            gate.tryAcquire(SignalType.TRACE);
        }
        assertThat(gate.tryAcquire(SignalType.TRACE)).isFalse();
        gate.release();
        assertThat(gate.tryAcquire(SignalType.TRACE)).isTrue();
    }

    @Test
    void zeroBudgetShedsEverything() {
        LoadShedGate gate = gate(0);
        assertThat(gate.tryAcquire(SignalType.TRACE)).isFalse();
        assertThat(gate.tryAcquire(SignalType.METRIC)).isFalse();
        assertThat(gate.tryAcquire(SignalType.LOG)).isFalse();
    }
}
