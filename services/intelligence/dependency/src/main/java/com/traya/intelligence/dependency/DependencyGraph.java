package com.traya.intelligence.dependency;

import java.util.List;
import java.util.Set;

/**
 * The live service dependency graph (ARCHITECTURE §3.5). In-process today;
 * this interface is the documented split-point if the graph ever outgrows
 * one process (ADR-3).
 */
public interface DependencyGraph {

    void observe(EdgeObservation observation);

    /** Tenants with at least one observed edge. */
    Set<String> tenants();

    /** All edges for a tenant, resource nodes included. */
    List<ServiceEdge> edges(String tenantId);

    /** Services that (transitively) call {@code service}, up to {@code hops}. */
    Set<String> upstream(String tenantId, String service, int hops);

    /** Services (and resources) that {@code service} transitively calls, up to {@code hops}. */
    Set<String> downstream(String tenantId, String service, int hops);

    /** Rolling health in [0,1]; 1.0 when the node is unknown or has no signal. */
    double nodeHealth(String tenantId, String service);

    /** Drop edges not seen since {@code nowMillis} minus the staleness window. */
    void prune(long nowMillis);
}
