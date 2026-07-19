import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { Background, Handle, Position, ReactFlow, type Edge, type Node, type NodeProps } from "@xyflow/react";
import { api, type GraphEdge, type GraphNode } from "../api";
import { healthColor } from "../components/badges";
import { layerLayout } from "../lib/graphLayout";

type ServiceNodeData = { label: string; health: number; type: string };

function ServiceNode({ data }: NodeProps) {
  const { label, health, type } = data as ServiceNodeData;
  return (
    <div
      className="rounded border-2 bg-neutral-900 px-4 py-2 text-sm"
      style={{ borderColor: healthColor(health) }}
    >
      <Handle type="target" position={Position.Left} />
      <div className="font-medium text-neutral-200">{label}</div>
      <div className="text-xs text-neutral-500">
        {type} · health {(health * 100).toFixed(0)}%
      </div>
      <Handle type="source" position={Position.Right} />
    </div>
  );
}

const nodeTypes = { service: ServiceNode };

/** Live topology colored by health; unhealthy providers are where to look first. */
export default function Dependencies() {
  const [graph, setGraph] = useState<{ nodes: GraphNode[]; edges: GraphEdge[] } | null>(null);
  const [selected, setSelected] = useState<string | null>(null);

  useEffect(() => {
    api.dependencies().then(setGraph).catch(() => setGraph({ nodes: [], edges: [] }));
  }, []);

  const flow = useMemo(() => {
    if (!graph) {
      return { nodes: [] as Node[], edges: [] as Edge[] };
    }
    const positions = new Map(layerLayout(graph.nodes, graph.edges).map((p) => [p.name, p]));
    const nodes: Node[] = graph.nodes.map((node) => ({
      id: node.name,
      type: "service",
      position: { x: positions.get(node.name)?.x ?? 0, y: positions.get(node.name)?.y ?? 0 },
      data: { label: node.name, health: node.health, type: node.type },
    }));
    const edges: Edge[] = graph.edges.map((edge) => ({
      id: `${edge.caller}->${edge.callee}`,
      source: edge.caller,
      target: edge.callee,
      animated: edge.errorRate > 0.1,
      label: edge.errorRate > 0 ? `${(edge.errorRate * 100).toFixed(0)}% err` : undefined,
      style: { stroke: healthColor(edge.health), strokeWidth: 1.5 },
      labelStyle: { fill: "#f87171", fontSize: 10 },
      labelBgStyle: { fill: "#171717" },
    }));
    return { nodes, edges };
  }, [graph]);

  if (!graph) {
    return <p className="text-sm text-neutral-500">Loading topology…</p>;
  }
  if (graph.nodes.length === 0) {
    return (
      <p className="text-sm text-neutral-500">
        No dependency edges observed yet — feed some traces through the gateway.
      </p>
    );
  }
  return (
    <div className="flex gap-4">
      <div className="h-[70vh] flex-1 rounded border border-neutral-800">
        <ReactFlow
          nodes={flow.nodes}
          edges={flow.edges}
          nodeTypes={nodeTypes}
          onNodeClick={(_, node) => setSelected(node.id)}
          fitView
          proOptions={{ hideAttribution: true }}
          colorMode="dark"
        >
          <Background color="#262626" />
        </ReactFlow>
      </div>
      {selected && (
        <aside className="w-64 rounded border border-neutral-800 bg-neutral-900 p-4 text-sm">
          <h3 className="mb-2 font-semibold">{selected}</h3>
          <p className="mb-3 text-xs text-neutral-500">
            health {((graph.nodes.find((n) => n.name === selected)?.health ?? 1) * 100).toFixed(0)}%
          </p>
          <Link to={`/?service=${selected}`} className="text-xs text-amber-500 hover:underline">
            view service on overview →
          </Link>
        </aside>
      )}
    </div>
  );
}
