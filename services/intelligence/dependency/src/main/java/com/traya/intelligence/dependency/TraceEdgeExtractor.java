package com.traya.intelligence.dependency;

import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Turns raw spans into caller→callee observations. Spans of one trace share
 * a Kafka partition, so a small per-trace buffer is enough to pair children
 * with parents even when children arrive first (they usually end first).
 * Resource dependencies (db.system.name, or db.system before it) resolve immediately.
 *
 * <p>Not thread-safe; call from the single consumer thread.
 */
public final class TraceEdgeExtractor {

    // ponytail: fixed buffer bounds, tune when a real workload shows pressure
    static final long TRACE_QUIET_MILLIS = 30_000;
    static final int MAX_BUFFERED_TRACES = 100_000;

    private record SpanInfo(String service, long tsMillis, double latencyMs, boolean error) {}

    private static final class Trace {
        final Map<String, SpanInfo> spansById = new HashMap<>();
        final List<Signal> unresolved = new ArrayList<>();
        long lastSeenMillis;
    }

    private final Map<String, Trace> traces = new HashMap<>();

    /** Feeds one span; returns any edges that became resolvable right away. */
    public List<EdgeObservation> observe(Signal span) {
        if (span.type() != SignalType.TRACE) {
            return List.of();
        }
        List<EdgeObservation> edges = new ArrayList<>();
        long tsMillis = span.timestampUnixNano() / 1_000_000;
        Trace trace = traces.computeIfAbsent(span.traceId(), id -> new Trace());
        trace.lastSeenMillis = Math.max(trace.lastSeenMillis, tsMillis);
        trace.spansById.put(span.spanId(), new SpanInfo(span.serviceName(), tsMillis, latencyMs(span), isError(span)));

        String dbSystem = span.attributes().get("db.system.name");
        if (dbSystem == null || dbSystem.isBlank()) {
            dbSystem = span.attributes().get("db.system");
        }
        if (dbSystem != null && !dbSystem.isBlank()) {
            edges.add(new EdgeObservation(
                    span.tenantId(), span.serviceName(), "db:" + dbSystem, tsMillis, latencyMs(span), isError(span)));
        }

        if (span.parentSpanId() != null) {
            EdgeObservation edge = resolve(trace, span);
            if (edge == null) {
                trace.unresolved.add(span);
            } else if (edge != SAME_SERVICE) {
                edges.add(edge);
            }
        }
        // spans already buffered may have been waiting for this one as their parent
        trace.unresolved.removeIf(pending -> {
            EdgeObservation edge = resolve(trace, pending);
            if (edge == null) {
                return false;
            }
            if (edge != SAME_SERVICE) {
                edges.add(edge);
            }
            return true;
        });
        return edges;
    }

    /** Evicts traces quiet past the window; anything still unresolved is dropped (sampled-out parents). */
    public void flush(long nowMillis) {
        Iterator<Trace> iterator = traces.values().iterator();
        while (iterator.hasNext()) {
            if (nowMillis - iterator.next().lastSeenMillis > TRACE_QUIET_MILLIS) {
                iterator.remove();
            }
        }
        // hard bound: shed oldest traces first if the buffer ever runs away
        while (traces.size() > MAX_BUFFERED_TRACES) {
            String oldest = traces.entrySet().stream()
                    .min(Map.Entry.comparingByValue((a, b) -> Long.compare(a.lastSeenMillis, b.lastSeenMillis)))
                    .map(Map.Entry::getKey)
                    .orElseThrow();
            traces.remove(oldest);
        }
    }

    int bufferedTraces() {
        return traces.size();
    }

    /** Returns null while the parent is unknown, SAME_SERVICE for internal spans, else the edge. */
    private EdgeObservation resolve(Trace trace, Signal child) {
        SpanInfo parent = trace.spansById.get(child.parentSpanId());
        if (parent == null || parent.service().equals(child.serviceName())) {
            return parent == null ? null : SAME_SERVICE;
        }
        return new EdgeObservation(
                child.tenantId(),
                parent.service(),
                child.serviceName(),
                child.timestampUnixNano() / 1_000_000,
                latencyMs(child),
                isError(child));
    }

    // sentinel: parent found but internal to one service, no edge to emit
    private static final EdgeObservation SAME_SERVICE = new EdgeObservation("", "", "", 0, 0, false);

    private static double latencyMs(Signal span) {
        return span.durationNanos() == null ? 0 : span.durationNanos() / 1_000_000.0;
    }

    private static boolean isError(Signal span) {
        return "ERROR".equals(span.statusCode());
    }
}
