package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;

/** Error spans grouped by hop in the blast window — "which hop broke" (ClickHouse adapter). */
public interface ErrorSpanSource {

    record ErrorSpanGroup(String service, String spanName, long errorCount, long firstSeenMillis) {}

    List<ErrorSpanGroup> errorSpans(String tenantId, Set<String> services, long fromMillis, long toMillis);
}
