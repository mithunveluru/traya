package com.traya.intelligence.dependency;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal read surface for the graph. api-bff fronts this for humans (#12)
 * and owns end-user auth; tenant arrives explicitly on this internal hop.
 */
@RestController
class DependencyController {

    record Node(String name, String type, double health) {}

    record Edge(String caller, String callee, double weight, double errorRate, double latencyMs, double health) {}

    record GraphResponse(List<Node> nodes, List<Edge> edges) {}

    private final DependencyGraph graph;

    DependencyController(DependencyGraph graph) {
        this.graph = graph;
    }

    @GetMapping("/api/v1/dependencies")
    GraphResponse dependencies(@RequestParam String tenant) {
        List<ServiceEdge> serviceEdges = graph.edges(tenant);
        Set<String> names = new LinkedHashSet<>();
        List<Edge> edges = new ArrayList<>();
        for (ServiceEdge e : serviceEdges) {
            names.add(e.caller());
            names.add(e.callee());
            edges.add(new Edge(e.caller(), e.callee(), e.weight(), e.errorRate(), e.latencyEwmaMs(), e.health()));
        }
        List<Node> nodes = names.stream()
                .map(name ->
                        new Node(name, name.startsWith("db:") ? "resource" : "service", graph.nodeHealth(tenant, name)))
                .toList();
        return new GraphResponse(nodes, edges);
    }
}
