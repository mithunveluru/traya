package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;

/** Narrow read port over the control-plane change log (#9 fills it; Postgres adapter in the app). */
public interface ChangeEventSource {

    record ChangeEvent(String service, String eventType, String version, long occurredAtMillis, String id) {}

    List<ChangeEvent> changesBetween(String tenantId, Set<String> services, long fromMillis, long toMillis);
}
