package com.traya.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SignalTest {

    @Test
    void rejectsBlankRequiredFields() {
        assertThrows(IllegalArgumentException.class, () -> Signal.builder()
                .tenantId(" ")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("m")
                .timestampUnixNano(1L)
                .build());
    }

    @Test
    void rejectsNonPositiveTimestamp() {
        assertThrows(IllegalArgumentException.class, () -> Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("m")
                .timestampUnixNano(0L)
                .build());
    }

    @Test
    void traceRequiresTraceAndSpanIds() {
        assertThrows(IllegalArgumentException.class, () -> Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.TRACE)
                .name("span")
                .timestampUnixNano(1L)
                .build());
    }

    @Test
    void attributesAreDefensivelyCopied() {
        Map<String, String> attrs = new HashMap<>(Map.of("k", "v"));
        Signal s = Signal.builder()
                .tenantId("acme")
                .serviceName("checkout")
                .type(SignalType.METRIC)
                .name("m")
                .timestampUnixNano(1L)
                .attributes(attrs)
                .build();
        attrs.put("k2", "v2");
        assertEquals(Map.of("k", "v"), s.attributes());
        assertThrows(UnsupportedOperationException.class, () -> s.attributes().put("x", "y"));
    }
}
