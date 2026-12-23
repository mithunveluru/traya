package com.traya.intelligence.dependency;

import static org.assertj.core.api.Assertions.assertThat;

import com.traya.telemetry.Signal;
import com.traya.telemetry.SignalType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TraceEdgeExtractorTest {

    private static final long TS = 1_700_000_000_000L * 1_000_000; // nanos

    private static Signal span(String service, String traceId, String spanId, String parentSpanId) {
        return span(service, traceId, spanId, parentSpanId, Map.of());
    }

    private static Signal span(
            String service, String traceId, String spanId, String parentSpanId, Map<String, String> attributes) {
        return Signal.builder()
                .tenantId("t1")
                .serviceName(service)
                .type(SignalType.TRACE)
                .name("op")
                .timestampUnixNano(TS)
                .traceId(traceId)
                .spanId(spanId)
                .parentSpanId(parentSpanId)
                .durationNanos(5_000_000L)
                .statusCode("ERROR")
                .attributes(attributes)
                .build();
    }

    @Test
    void parentThenChildYieldsEdge() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        assertThat(extractor.observe(span("svc-a", "tr1", "p1", null))).isEmpty();
        List<EdgeObservation> edges = extractor.observe(span("svc-b", "tr1", "c1", "p1"));
        assertThat(edges).hasSize(1);
        EdgeObservation edge = edges.get(0);
        assertThat(edge.caller()).isEqualTo("svc-a");
        assertThat(edge.callee()).isEqualTo("svc-b");
        assertThat(edge.error()).isTrue();
        assertThat(edge.latencyMs()).isEqualTo(5.0);
    }

    @Test
    void childBeforeParentResolvesWhenParentArrives() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        assertThat(extractor.observe(span("svc-b", "tr1", "c1", "p1"))).isEmpty();
        List<EdgeObservation> edges = extractor.observe(span("svc-a", "tr1", "p1", null));
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).caller()).isEqualTo("svc-a");
        assertThat(edges.get(0).callee()).isEqualTo("svc-b");
    }

    @Test
    void sameServiceParentChildEmitsNoEdge() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        extractor.observe(span("svc-a", "tr1", "p1", null));
        assertThat(extractor.observe(span("svc-a", "tr1", "c1", "p1"))).isEmpty();
    }

    @Test
    void dbSystemAttributeYieldsResourceEdge() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        List<EdgeObservation> edges =
                extractor.observe(span("svc-a", "tr1", "p1", null, Map.of("db.system", "postgres")));
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).caller()).isEqualTo("svc-a");
        assertThat(edges.get(0).callee()).isEqualTo("db:postgres");
    }

    @Test
    void theStableDatabaseAttributeYieldsAResourceEdge() {
        List<EdgeObservation> edges = new TraceEdgeExtractor()
                .observe(span("svc-a", "tr1", "p1", null, Map.of("db.system.name", "postgresql")));
        assertThat(edges).singleElement().satisfies(edge -> assertThat(edge.callee())
                .isEqualTo("db:postgresql"));
    }

    @Test
    void aBlankDatabaseAttributeDoesNotHideTheOldOne() {
        List<EdgeObservation> edges = new TraceEdgeExtractor()
                .observe(span("svc-a", "tr1", "p1", null, Map.of("db.system.name", "", "db.system", "redis")));
        assertThat(edges).singleElement().satisfies(edge -> assertThat(edge.callee())
                .isEqualTo("db:redis"));
    }

    @Test
    void tracesAreIsolatedFromEachOther() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        extractor.observe(span("svc-a", "tr1", "p1", null));
        // same span id in a different trace must not resolve against tr1's parent
        assertThat(extractor.observe(span("svc-b", "tr2", "c1", "p1"))).isEmpty();
    }

    @Test
    void quietTracesAreEvictedOnFlush() {
        TraceEdgeExtractor extractor = new TraceEdgeExtractor();
        extractor.observe(span("svc-b", "tr1", "c1", "p1"));
        assertThat(extractor.bufferedTraces()).isEqualTo(1);
        extractor.flush(TS / 1_000_000 + TraceEdgeExtractor.TRACE_QUIET_MILLIS + 1);
        assertThat(extractor.bufferedTraces()).isZero();
        // parent arriving after eviction cannot resolve the dropped child
        assertThat(extractor.observe(span("svc-a", "tr1", "p1", null))).isEmpty();
    }
}
