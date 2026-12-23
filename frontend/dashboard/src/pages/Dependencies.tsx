import { useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import {
  Background,
  Controls,
  Handle,
  MiniMap,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from "@xyflow/react";
import { Database, Server, Share2 } from "lucide-react";
import { api } from "../api";
import {
  Card,
  CardSkeleton,
  EmptyState,
  ErrorState,
  HealthDot,
  PageHeader,
  Section,
} from "../components/ui";
import { Meter } from "../components/ui/meter";
import { layerLayout } from "../lib/graphLayout";
import { color, healthColor, healthTone } from "../lib/theme";

type NodeData = {
  label: string;
  health: number;
  kind: string;
  dimmed: boolean;
  selected: boolean;
};

function ServiceNode({ data }: NodeProps) {
  const { label, health, kind, dimmed, selected } = data as NodeData;
  const tone = healthTone(health);
  const Icon = kind === "resource" ? Database : Server;
  return (
    <div
      className={`min-w-[168px] rounded-[12px] border bg-surface px-3.5 py-2.5 transition-all duration-200 ${
        selected
          ? "border-brand shadow-[var(--shadow-hover)] ring-2 ring-brand/15"
          : "border-hairline shadow-[var(--shadow-raise)] hover:shadow-[var(--shadow-hover)]"
      } ${dimmed ? "opacity-35" : "opacity-100"}`}
    >
      <Handle
        type="target"
        position={Position.Left}
        className="!h-1.5 !w-1.5 !border-0 !bg-hairline-strong"
      />
      <div className="flex items-center gap-2">
        <Icon size={14} className={kind === "resource" ? "text-infra" : "text-ink-3"} />
        <span className="text-[13px] font-medium text-ink">{label}</span>
        <HealthDot health={health} size={7} />
      </div>
      <div className="mt-1.5 flex items-center gap-2">
        <Meter value={health} label={`${label} health`} tone="health" width="w-16" />
        <span className="text-[11px] text-ink-3 tnum">{(health * 100).toFixed(0)}%</span>
      </div>
      {tone !== "ok" && (
        <div className="mt-1 text-[11px] font-medium" style={{ color: healthColor(health) }}>
          {tone === "crit" ? "unhealthy" : "degraded"}
        </div>
      )}
      <Handle
        type="source"
        position={Position.Right}
        className="!h-1.5 !w-1.5 !border-0 !bg-hairline-strong"
      />
    </div>
  );
}

const nodeTypes = { service: ServiceNode };

/**
 * The live service map, inferred from traces. Selecting a node isolates its
 * immediate neighbourhood so a blast radius is legible at a glance; failing
 * edges animate to show current still flowing through a broken hop.
 */
export default function Dependencies() {
  const [selected, setSelected] = useState<string | null>(null);

  // a failed fetch must not masquerade as an empty topology
  const {
    data: graph,
    error: failed,
    isPending,
  } = useQuery({
    queryKey: ["dependencies"],
    queryFn: () => api.dependencies(),
  });

  const neighbourhood = useMemo(() => {
    if (!graph || !selected) return null;
    const near = new Set<string>([selected]);
    graph.edges.forEach((e) => {
      if (e.caller === selected) near.add(e.callee);
      if (e.callee === selected) near.add(e.caller);
    });
    return near;
  }, [graph, selected]);

  const flow = useMemo(() => {
    if (!graph) return { nodes: [] as Node[], edges: [] as Edge[] };
    const positions = new Map(layerLayout(graph.nodes, graph.edges).map((p) => [p.name, p]));
    const nodes: Node[] = graph.nodes.map((node) => ({
      id: node.name,
      type: "service",
      position: { x: positions.get(node.name)?.x ?? 0, y: positions.get(node.name)?.y ?? 0 },
      data: {
        label: node.name,
        health: node.health,
        kind: node.type,
        selected: selected === node.name,
        dimmed: Boolean(neighbourhood && !neighbourhood.has(node.name)),
      },
    }));
    const edges: Edge[] = graph.edges.map((edge) => {
      const failing = edge.errorRate > 0.01;
      const related =
        !neighbourhood || (neighbourhood.has(edge.caller) && neighbourhood.has(edge.callee));
      return {
        id: `${edge.caller}->${edge.callee}`,
        source: edge.caller,
        target: edge.callee,
        className: failing ? "edge-flow" : undefined,
        label: failing ? `${(edge.errorRate * 100).toFixed(0)}%` : undefined,
        style: {
          stroke: failing ? healthColor(edge.health) : color.hairlineStrong,
          strokeWidth: failing ? 2 : 1.25,
          opacity: related ? 1 : 0.2,
        },
        labelStyle: { fill: color.crit, fontSize: 10, fontWeight: 600 },
        labelBgStyle: { fill: color.surface },
        labelBgPadding: [4, 2] as [number, number],
        labelBgBorderRadius: 4,
      };
    });
    return { nodes, edges };
  }, [graph, selected, neighbourhood]);

  if (failed) {
    return (
      <div>
        <PageHeader title="Dependencies" />
        <ErrorState>
          Couldn’t reach the dependency graph — the intelligence service may be down. This is not
          the same as an empty topology.
        </ErrorState>
      </div>
    );
  }

  if (isPending || !graph) {
    return (
      <div>
        <PageHeader title="Dependencies" />
        <CardSkeleton height={520} />
      </div>
    );
  }

  if (graph.nodes.length === 0) {
    return (
      <div>
        <PageHeader title="Dependencies" />
        <EmptyState
          icon={<Share2 size={20} />}
          title="No topology yet"
          description="Traya infers this map from trace spans — no configuration, no manual wiring. Send traces through the gateway and edges appear within seconds."
          action={
            <Link to="/services" className="text-[13px] font-medium text-brand hover:underline">
              See discovered services →
            </Link>
          }
        />
      </div>
    );
  }

  const node = graph.nodes.find((n) => n.name === selected);
  const callers = graph.edges.filter((e) => e.callee === selected);
  const callees = graph.edges.filter((e) => e.caller === selected);

  return (
    <div>
      <PageHeader
        title="Dependencies"
        description="Inferred live from traces. Failing hops animate; select a service to isolate its neighbourhood."
      />
      {/* the topology as text — the canvas is unreachable by keyboard or SR */}
      <ul className="sr-only">
        {graph.nodes.map((n) => (
          <li key={n.name}>
            {n.name} ({n.type}) — health {(n.health * 100).toFixed(0)}%, calls{" "}
            {graph.edges
              .filter((e) => e.caller === n.name)
              .map((e) => `${e.callee} at ${(e.errorRate * 100).toFixed(0)}% error rate`)
              .join(", ") || "nothing"}
          </li>
        ))}
      </ul>
      <div className="flex flex-col gap-5 xl:flex-row">
        <Card className="h-[620px] min-w-0 flex-1 overflow-hidden" aria-hidden>
          <ReactFlow
            nodes={flow.nodes}
            edges={flow.edges}
            nodeTypes={nodeTypes}
            onNodeClick={(_, n) => setSelected(n.id)}
            onPaneClick={() => setSelected(null)}
            fitView
            fitViewOptions={{ padding: 0.2 }}
            minZoom={0.3}
            maxZoom={1.8}
            proOptions={{ hideAttribution: true }}
          >
            <Background color={color.hairlineStrong} gap={24} size={1} />
            <Controls showInteractive={false} className="!shadow-[var(--shadow-raise)]" />
            <MiniMap
              pannable
              zoomable
              nodeColor={(n) => healthColor((n.data as NodeData).health)}
              maskColor="rgba(248,247,244,.75)"
              style={{ background: color.surface }}
            />
          </ReactFlow>
        </Card>

        <div className="w-full shrink-0 xl:w-[264px]">
          {node ? (
            <Section title="Selected">
              <Card className="p-4">
                <div className="flex items-center gap-2">
                  <HealthDot health={node.health} />
                  <h3 className="text-[14px] font-semibold text-ink">{node.name}</h3>
                </div>
                <p className="mt-1 text-[12px] text-ink-3">
                  {node.type} · health {(node.health * 100).toFixed(0)}%
                </p>

                <div className="mt-4">
                  <div className="text-[11px] font-medium uppercase tracking-wider text-ink-3">
                    Called by
                  </div>
                  {callers.length === 0 ? (
                    <p className="mt-1 text-[13px] text-ink-3">Entry point</p>
                  ) : (
                    callers.map((e) => (
                      <button
                        key={e.caller}
                        onClick={() => setSelected(e.caller)}
                        className="mt-1 block w-full truncate text-left text-[13px] text-ink-2 hover:text-brand"
                      >
                        {e.caller}
                      </button>
                    ))
                  )}
                </div>

                <div className="mt-4">
                  <div className="text-[11px] font-medium uppercase tracking-wider text-ink-3">
                    Depends on
                  </div>
                  {callees.length === 0 ? (
                    <p className="mt-1 text-[13px] text-ink-3">Leaf dependency</p>
                  ) : (
                    callees.map((e) => (
                      <button
                        key={e.callee}
                        onClick={() => setSelected(e.callee)}
                        className="mt-1 flex w-full items-center justify-between gap-2 text-left text-[13px] text-ink-2 hover:text-brand"
                      >
                        <span className="truncate">{e.callee}</span>
                        {e.errorRate > 0.01 && (
                          <span className="shrink-0 text-[11px] font-medium text-crit tnum">
                            {(e.errorRate * 100).toFixed(0)}% err
                          </span>
                        )}
                      </button>
                    ))
                  )}
                </div>
              </Card>
            </Section>
          ) : (
            <Section title="Legend">
              <Card className="flex flex-col gap-2.5 p-4 text-[13px] text-ink-2">
                <div className="flex items-center gap-2">
                  <HealthDot health={1} /> Healthy
                </div>
                <div className="flex items-center gap-2">
                  <HealthDot health={0.7} /> Degraded
                </div>
                <div className="flex items-center gap-2">
                  <HealthDot health={0.2} /> Unhealthy
                </div>
                <div className="mt-1 border-t border-hairline pt-2.5 text-[12px] text-ink-3">
                  Animated edges carry errors. Click any service to trace its blast radius.
                </div>
              </Card>
            </Section>
          )}
        </div>
      </div>
    </div>
  );
}
