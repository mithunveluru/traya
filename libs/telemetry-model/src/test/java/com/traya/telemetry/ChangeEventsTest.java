package com.traya.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ChangeEventsTest {

    @Test
    void idIsStableForSameKeyAndDistinctAcrossKeys() {
        String id = ChangeEvents.idFor("deploy:payment:v2.3.1");
        assertEquals(id, ChangeEvents.idFor("deploy:payment:v2.3.1"));
        assertNotEquals(id, ChangeEvents.idFor("deploy:payment:v2.3.2"));
        assertTrue(id.startsWith("evt_"));
    }

    @Test
    void fallbackKeyHandlesNullVersion() {
        assertEquals("t:svc:deploy::100", ChangeEvents.idempotencyKey("t", "svc", "deploy", null, 100));
    }
}
