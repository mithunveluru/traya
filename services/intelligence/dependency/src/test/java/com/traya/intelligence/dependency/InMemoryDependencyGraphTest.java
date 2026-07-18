package com.traya.intelligence.dependency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

import org.junit.jupiter.api.Test;

class InMemoryDependencyGraphTest {

    private static final long NOW = 1_700_000_000_000L;

    private static EdgeObservation call(String caller, String callee, long ts, double latencyMs, boolean error) {
        return new EdgeObservation("t1", caller, callee, ts, latencyMs, error);
    }

    @Test
    void observationsAccumulateWeightAndErrorRate() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("a", "b", NOW, 10, false));
        graph.observe(call("a", "b", NOW + 1, 10, true));

        ServiceEdge edge = graph.edges("t1").get(0);
        assertThat(edge.caller()).isEqualTo("a");
        assertThat(edge.callee()).isEqualTo("b");
        assertThat(edge.weight()).isCloseTo(2.0, offset(0.01));
        assertThat(edge.errorRate()).isCloseTo(0.5, offset(0.01));
        assertThat(edge.health()).isLessThan(1.0);
    }

    @Test
    void weightDecaysWithSpanTime() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("a", "b", NOW, 10, false));
        // one half-life later the first call contributes ~0.5
        graph.observe(call("a", "b", NOW + InMemoryDependencyGraph.HALF_LIFE_MILLIS, 10, false));

        assertThat(graph.edges("t1").get(0).weight()).isCloseTo(1.5, offset(0.01));
    }

    @Test
    void staleEdgesArePruned() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("a", "b", NOW, 10, false));
        graph.observe(call("a", "c", NOW + InMemoryDependencyGraph.STALE_AFTER_MILLIS + 60_000, 10, false));

        graph.prune(NOW + InMemoryDependencyGraph.STALE_AFTER_MILLIS + 60_000);

        assertThat(graph.edges("t1")).hasSize(1);
        assertThat(graph.edges("t1").get(0).callee()).isEqualTo("c");
        assertThat(graph.upstream("t1", "b", 1)).isEmpty();
    }

    @Test
    void upstreamAndDownstreamTraverseHops() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("edge", "checkout", NOW, 5, false));
        graph.observe(call("checkout", "payment", NOW, 5, false));
        graph.observe(call("payment", "db:postgres", NOW, 5, false));

        assertThat(graph.upstream("t1", "payment", 1)).containsExactly("checkout");
        assertThat(graph.upstream("t1", "payment", 2)).containsExactlyInAnyOrder("checkout", "edge");
        assertThat(graph.downstream("t1", "checkout", 2)).containsExactlyInAnyOrder("payment", "db:postgres");
        assertThat(graph.downstream("t1", "checkout", 1)).containsExactly("payment");
    }

    @Test
    void latencyRegressionDegradesHealth() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        for (int i = 0; i < 50; i++) {
            graph.observe(call("a", "b", NOW + i, 10, false));
        }
        assertThat(graph.nodeHealth("t1", "b")).isCloseTo(1.0, offset(0.01));
        // sudden sustained latency spike: fast ewma outruns slow baseline
        for (int i = 0; i < 10; i++) {
            graph.observe(call("a", "b", NOW + 1_000 + i, 200, false));
        }
        assertThat(graph.nodeHealth("t1", "b")).isLessThanOrEqualTo(0.5);
    }

    @Test
    void errorsLowerNodeHealthOfTheCallee() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        for (int i = 0; i < 10; i++) {
            graph.observe(call("a", "b", NOW + i, 10, i % 2 == 0));
        }
        assertThat(graph.nodeHealth("t1", "b")).isCloseTo(0.5, offset(0.05));
        // the caller's own health is untouched by its dependency's errors
        assertThat(graph.nodeHealth("t1", "a")).isEqualTo(1.0);
    }

    @Test
    void tenantsAreIsolated() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("a", "b", NOW, 10, false));
        assertThat(graph.edges("other")).isEmpty();
        assertThat(graph.upstream("other", "b", 2)).isEmpty();
    }

    @Test
    void unknownNodeHasPerfectHealth() {
        assertThat(new InMemoryDependencyGraph().nodeHealth("t1", "ghost")).isEqualTo(1.0);
    }

    @Test
    void traversalHandlesCyclesWithoutLooping() {
        InMemoryDependencyGraph graph = new InMemoryDependencyGraph();
        graph.observe(call("a", "b", NOW, 5, false));
        graph.observe(call("b", "a", NOW, 5, false));
        assertThat(graph.downstream("t1", "a", 10)).containsExactly("b");
        assertThat(graph.upstream("t1", "a", 10)).containsExactly("b");
    }
}
