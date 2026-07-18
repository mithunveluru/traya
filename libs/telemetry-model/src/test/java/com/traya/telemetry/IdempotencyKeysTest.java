package com.traya.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.Map;
import java.util.TreeMap;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class IdempotencyKeysTest {

    @Property
    void keyIsStableAcrossRebuilds(@ForAll("signals") Signal signal) {
        String first = IdempotencyKeys.forSignal(signal);
        Signal rebuilt = Signal.builder()
                .tenantId(signal.tenantId())
                .serviceName(signal.serviceName())
                .serviceVersion(signal.serviceVersion())
                .type(signal.type())
                .name(signal.name())
                .timestampUnixNano(signal.timestampUnixNano())
                .value(signal.value())
                .body(signal.body())
                .attributes(new TreeMap<>(signal.attributes()))
                .traceId(signal.traceId())
                .spanId(signal.spanId())
                .build();
        assertEquals(first, IdempotencyKeys.forSignal(rebuilt));
    }

    @Property
    void attributeOrderDoesNotChangeKey(@ForAll("attrs") Map<String, String> attrs) {
        Signal a = metric(attrs);
        Signal b = metric(new TreeMap<>(attrs).descendingMap());
        assertEquals(IdempotencyKeys.forSignal(a), IdempotencyKeys.forSignal(b));
    }

    @Test
    void distinctTimestampsProduceDistinctKeys() {
        Signal a = metric(Map.of());
        Signal b = Signal.builder()
                .tenantId(a.tenantId())
                .serviceName(a.serviceName())
                .type(SignalType.METRIC)
                .name(a.name())
                .timestampUnixNano(a.timestampUnixNano() + 1)
                .build();
        assertNotEquals(IdempotencyKeys.forSignal(a), IdempotencyKeys.forSignal(b));
    }

    @Test
    void traceKeyUsesTraceAndSpanIds() {
        Signal span = Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.TRACE)
                .name("http.request")
                .timestampUnixNano(1L)
                .traceId("t1")
                .spanId("s1")
                .build();
        assertEquals("acme:t1:s1", IdempotencyKeys.forSignal(span));
    }

    private static Signal metric(Map<String, String> attrs) {
        return Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("http.server.duration")
                .timestampUnixNano(1737045600000000000L)
                .value(512.0)
                .attributes(attrs)
                .build();
    }

    @Provide
    Arbitrary<Map<String, String>> attrs() {
        return Arbitraries.maps(
                        Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(8),
                        Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(8))
                .ofMaxSize(5);
    }

    @Provide
    Arbitrary<Signal> signals() {
        Arbitrary<String> word = Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(10);
        return Arbitraries.of(SignalType.values())
                .flatMap(type -> word.flatMap(
                        tenant -> word.flatMap(service -> word.flatMap(name -> attrs().map(attrs -> Signal.builder()
                                .tenantId(tenant)
                                .serviceName(service)
                                .type(type)
                                .name(name)
                                .timestampUnixNano(1737045600000000000L)
                                .value(type == SignalType.METRIC ? 1.0 : null)
                                .body(type == SignalType.LOG ? "boom" : null)
                                .attributes(attrs)
                                .traceId(type == SignalType.TRACE ? "trace-1" : null)
                                .spanId(type == SignalType.TRACE ? "span-1" : null)
                                .build())))));
    }
}
