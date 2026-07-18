package com.traya.intelligence.dependency;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Weighted, decaying, per-tenant adjacency graph. Weights decay with span
 * time (10-minute half-life) so replaying old traces reconstructs the same
 * graph state — the topic, not this object, is the source of truth (ADR-4/-3).
 */
public final class InMemoryDependencyGraph implements DependencyGraph {

    // ponytail: fixed tuning constants, promote to config when detection tuning starts
    static final long HALF_LIFE_MILLIS = 10 * 60 * 1_000;
    static final long STALE_AFTER_MILLIS = 30 * 60 * 1_000;
    static final double PRUNE_BELOW_WEIGHT = 0.01;
    private static final double FAST_ALPHA = 0.3;
    private static final double SLOW_ALPHA = 0.05;
    private static final double LATENCY_DEGRADED_FACTOR = 2.0;

    private static final class EdgeStats {
        double weight;
        double errorWeight;
        double latencyFast;
        double latencySlow;
        long lastSeenMillis;

        void observe(EdgeObservation o) {
            if (o.timestampMillis() > lastSeenMillis && lastSeenMillis > 0) {
                double decay = Math.exp(-Math.log(2) * (o.timestampMillis() - lastSeenMillis) / HALF_LIFE_MILLIS);
                weight *= decay;
                errorWeight *= decay;
            }
            weight += 1;
            errorWeight += o.error() ? 1 : 0;
            latencyFast =
                    latencyFast == 0 ? o.latencyMs() : FAST_ALPHA * o.latencyMs() + (1 - FAST_ALPHA) * latencyFast;
            latencySlow =
                    latencySlow == 0 ? o.latencyMs() : SLOW_ALPHA * o.latencyMs() + (1 - SLOW_ALPHA) * latencySlow;
            lastSeenMillis = Math.max(lastSeenMillis, o.timestampMillis());
        }

        double errorRate() {
            return weight == 0 ? 0 : Math.min(1, errorWeight / weight);
        }

        double health() {
            double latencyFactor = latencySlow > 0 && latencyFast > LATENCY_DEGRADED_FACTOR * latencySlow ? 0.5 : 1.0;
            return Math.max(0, Math.min(1, (1 - errorRate()) * latencyFactor));
        }
    }

    private static final class TenantGraph {
        final Map<String, Map<String, EdgeStats>> forward = new HashMap<>();
        final Map<String, Set<String>> reverse = new HashMap<>();
    }

    private final Map<String, TenantGraph> tenants = new ConcurrentHashMap<>();

    @Override
    public void observe(EdgeObservation o) {
        TenantGraph graph = tenants.computeIfAbsent(o.tenantId(), t -> new TenantGraph());
        synchronized (graph) {
            graph.forward
                    .computeIfAbsent(o.caller(), c -> new HashMap<>())
                    .computeIfAbsent(o.callee(), c -> new EdgeStats())
                    .observe(o);
            graph.reverse.computeIfAbsent(o.callee(), c -> new HashSet<>()).add(o.caller());
        }
    }

    @Override
    public Set<String> tenants() {
        return Set.copyOf(tenants.keySet());
    }

    @Override
    public List<ServiceEdge> edges(String tenantId) {
        TenantGraph graph = tenants.get(tenantId);
        if (graph == null) {
            return List.of();
        }
        List<ServiceEdge> result = new ArrayList<>();
        synchronized (graph) {
            graph.forward.forEach((caller, callees) -> callees.forEach((callee, stats) -> result.add(new ServiceEdge(
                    caller,
                    callee,
                    stats.weight,
                    stats.errorRate(),
                    stats.latencyFast,
                    stats.health(),
                    stats.lastSeenMillis))));
        }
        return result;
    }

    @Override
    public Set<String> upstream(String tenantId, String service, int hops) {
        return traverse(tenantId, service, hops, true);
    }

    @Override
    public Set<String> downstream(String tenantId, String service, int hops) {
        return traverse(tenantId, service, hops, false);
    }

    @Override
    public double nodeHealth(String tenantId, String service) {
        TenantGraph graph = tenants.get(tenantId);
        if (graph == null) {
            return 1.0;
        }
        synchronized (graph) {
            // incoming calls carry the callee's failure signal, so they define node health
            double weightSum = 0;
            double healthSum = 0;
            for (Map<String, EdgeStats> callees : graph.forward.values()) {
                EdgeStats stats = callees.get(service);
                if (stats != null && stats.weight > 0) {
                    weightSum += stats.weight;
                    healthSum += stats.health() * stats.weight;
                }
            }
            return weightSum == 0 ? 1.0 : healthSum / weightSum;
        }
    }

    @Override
    public void prune(long nowMillis) {
        for (TenantGraph graph : tenants.values()) {
            synchronized (graph) {
                graph.forward.values().forEach(callees -> callees.entrySet()
                        .removeIf(e -> nowMillis - e.getValue().lastSeenMillis > STALE_AFTER_MILLIS
                                || e.getValue().weight < PRUNE_BELOW_WEIGHT));
                graph.forward.entrySet().removeIf(e -> e.getValue().isEmpty());
                graph.reverse.clear();
                graph.forward.forEach((caller, callees) -> callees.keySet().forEach(callee -> graph.reverse
                        .computeIfAbsent(callee, c -> new HashSet<>())
                        .add(caller)));
            }
        }
    }

    private Set<String> traverse(String tenantId, String service, int hops, boolean up) {
        TenantGraph graph = tenants.get(tenantId);
        Set<String> visited = new HashSet<>();
        if (graph == null) {
            return visited;
        }
        synchronized (graph) {
            Deque<String> frontier = new ArrayDeque<>(List.of(service));
            for (int hop = 0; hop < hops && !frontier.isEmpty(); hop++) {
                Deque<String> next = new ArrayDeque<>();
                for (String node : frontier) {
                    Set<String> neighbors = up
                            ? graph.reverse.getOrDefault(node, Set.of())
                            : graph.forward.getOrDefault(node, Map.of()).keySet();
                    for (String neighbor : neighbors) {
                        if (!neighbor.equals(service) && visited.add(neighbor)) {
                            next.add(neighbor);
                        }
                    }
                }
                frontier = next;
            }
        }
        return visited;
    }
}
