package com.traya.gateway;

import com.traya.telemetry.SignalType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Bounded in-flight budget so bursts shed instead of OOMing. Lowest-value
 * signals go first: logs, then metrics; traces survive longest because
 * correlation needs them most.
 */
@Component
class LoadShedGate {

    // ponytail: fixed shed ratios, make them config if tuning ever needed
    private static final double LOG_SHARE = 0.6;
    private static final double METRIC_SHARE = 0.8;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final Map<SignalType, Integer> limits = new EnumMap<>(SignalType.class);
    private final Map<SignalType, Counter> shedCounters = new EnumMap<>(SignalType.class);

    LoadShedGate(GatewayProperties properties, MeterRegistry registry) {
        int budget = properties.maxInFlight();
        limits.put(SignalType.LOG, (int) (budget * LOG_SHARE));
        limits.put(SignalType.METRIC, (int) (budget * METRIC_SHARE));
        limits.put(SignalType.TRACE, budget);
        for (SignalType type : SignalType.values()) {
            shedCounters.put(
                    type,
                    Counter.builder("traya_gateway_signals_shed_total")
                            .tag("type", type.name().toLowerCase())
                            .register(registry));
        }
        registry.gauge("traya_gateway_in_flight_signals", inFlight);
    }

    boolean tryAcquire(SignalType type) {
        int limit = limits.get(type);
        while (true) {
            int current = inFlight.get();
            if (current >= limit) {
                shedCounters.get(type).increment();
                return false;
            }
            if (inFlight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    void release() {
        inFlight.decrementAndGet();
    }
}
