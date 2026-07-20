import { useEffect, useMemo, useState } from "react";
import {
  Background,
  Handle,
  Position,
  ReactFlow,
  type Edge,
  type Node,
  type NodeProps,
} from "@xyflow/react";
import { api, type GraphEdge, type GraphNode } from "../api";
import { Empty, HealthDot, Loading, Panel, SectionTitle } from "../components/ui";
import { layerLayout } from "../lib/graphLayout";
import { color, healthColor } from "../lib/theme";

type ServiceNodeData = { label: string; health: number; type: string; selected: boolean };

function ServiceNode({ data }: NodeProps) {
  const { label, health, type, selected } = data as ServiceNodeData;
  return (
    <div
      className={`min-w-36 rounded-md border bg-white px-3 py-2 ${
        selected ? "border-indigo-500 ring-1 ring-indigo-200" : "border-slate-200"
      }`}
    >
      <Handle type="target" position={Position.Left} className="opacity-0" />
      <div className="flex items-center gap-1.5">
        <HealthDot health={health} />
        <span className="text-sm font-medium text-slate-900">{label}</span>
      </div>
      <div className="mt-0.5 pl-3.5 text-xs text-slate-500 tnum">
        {type === "resource" ? "resource · " : ""}
        {(health * 100).toFixed(0)}%
      </div>
      <Handle type="source" position={Position.Right} className="opacity-0" />
    </div>
  );
}

const nodeTypes = { service: ServiceNode };

/** Live topology, coloured only by health. Unhealthy providers are where to look first. */
export default function Dependencies() {
  const [graph, setGraph] = useState<{ nodes: GraphNode[]; edges: GraphEdge[] } | null>(null);
  const [selected, setSelected] = useState<string | null>(null);

  useEffect(() => {
    api
      .dependencies()
      .then(setGraph)
      .catch(() => setGraph({ nodes: [], edges: [] }));
  }, []);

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
        type: node.type,
        selected: selected === node.name,
      },
    }));
    const edges: Edge[] = graph.edges.map((edge) => ({
      id: `${edge.caller}->${edge.callee}`,
      source: edge.caller,
      target: edge.callee,
      // only failing edges draw attention: colour and a label, nothing else
      label: edge.errorRate > 0 ? `${(edge.errorRate * 100).toFixed(0)}% err` : undefined,
      style: {
        stroke: edge.errorRate > 0 ? healthColor(edge.health) : color.borderStrong,
        strokeWidth: 1.5,
      },
      labelStyle: { fill: color.critical, fontSize: 10 },
      labelBgStyle: { fill: color.surface },
    }));
    return { nodes, edges };
  }, [graph, selected]);

  if (!graph) return <Loading what="topology" />;
  if (graph.nodes.length === 0) {
    return <Empty>No dependencies observed yet — send traces through the gateway.</Empty>;
  }

  const node = graph.nodes.find((n) => n.name === selected);
  const upstream = graph.edges.filter((e) => e.callee === selected);
  const downstream = graph.edges.filter((e) => e.caller === selected);

  return (
    <div className="enter flex flex-col gap-2">
      <SectionTitle
        action={<span className="text-xs text-slate-400">Select a service for its dependencies</span>}
      >
        Service dependencies
      </SectionTitle>
      <div className="flex gap-4">
        <Panel className="h-[70vh] flex-1 overflow-hidden">
          <ReactFlow
            nodes={flow.nodes}
            edges={flow.edges}
            nodeTypes={nodeTypes}
            onNodeClick={(_, n) => setSelected(n.id)}
            onPaneClick={() => setSelected(null)}
            fitView
            proOptions={{ hideAttribution: true }}
          >
            <Background color={color.border} gap={20} />
          </ReactFlow>
        </Panel>
        {node && (
          <Panel className="w-64 shrink-0 p-4">
            <div className="flex items-center gap-1.5">
              <HealthDot health={node.health} />
              <h3 className="text-sm font-medium text-slate-900">{node.name}</h3>
            </div>
            <p className="mt-1 text-xs text-slate-500 tnum">
              health {(node.health * 100).toFixed(0)}%
            </p>
            <dl className="mt-3 flex flex-col gap-2 text-sm">
              <div>
                <dt className="text-xs text-slate-500">Called by</dt>
                <dd className="text-slate-700">
                  {upstream.length === 0 ? "—" : upstream.map((e) => e.caller).join(", ")}
                </dd>
              </div>
              <div>
                <dt className="text-xs text-slate-500">Depends on</dt>
                <dd className="text-slate-700">
                  {downstream.length === 0 ? "—" : downstream.map((e) => e.callee).join(", ")}
                </dd>
              </div>
            </dl>
          </Panel>
        )}
      </div>
    </div>
  );
}
