package com.traya.intelligence.correlation;

import java.util.List;
import java.util.Set;

/** Where failures in the blast window began, grouped by hop (ClickHouse adapter). */
public interface ErrorSpanSource {

    /** {@code caller} made the failed calls to {@code service}; empty when the service failed on its own. */
    record ErrorSpanGroup(String service, String caller, String spanName, long errorCount, long firstSeenMillis) {

        public ErrorSpanGroup(String service, String spanName, long errorCount, long firstSeenMillis) {
            this(service, "", spanName, errorCount, firstSeenMillis);
        }
    }

    List<ErrorSpanGroup> errorSpans(String tenantId, Set<String> services, long fromMillis, long toMillis);
}
