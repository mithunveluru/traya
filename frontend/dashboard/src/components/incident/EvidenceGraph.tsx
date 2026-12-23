import { useMemo } from "react";
import { Background, Handle, Position, ReactFlow, type NodeProps } from "@xyflow/react";
import type { Analysis, IncidentDetail } from "../../api";
import { buildEvidenceGraph } from "../../lib/evidenceGraph";
import { color } from "../../lib/theme";
import { Card } from "../ui";

type NodeData = { label: string; kind: string; score?: number };

const KIND: Record<string, { box: string; chip: string; label: string }> = {
  symptom: { box: "border-crit/30 bg-[#fbf0ee]", chip: "bg-crit", label: "Symptom" },
  candidate: { box: "border-hairline-strong bg-surface", chip: "bg-brand", label: "Hypothesis" },
  evidence: { box: "border-hairline bg-surface", chip: "bg-telemetry", label: "Evidence" },
  negative: {
    box: "border-dashed border-hairline-strong bg-sunken",
    chip: "bg-ink-3",
    label: "Ruled out",
  },
};

function EvidenceNode({ data }: NodeProps) {
  const { label, kind, score } = data as NodeData;
  const style = KIND[kind] ?? KIND.evidence;
  return (
    <div
      className={`max-w-[280px] rounded-[10px] border px-3 py-2.5 shadow-[var(--shadow-raise)] transition-shadow hover:shadow-[var(--shadow-hover)] ${style.box}`}
    >
      <Handle type="target" position={Position.Right} className="!opacity-0" />
      <div className="mb-1 flex items-center gap-1.5">
        <span className={`h-1.5 w-1.5 rounded-full ${style.chip}`} />
        <span className="text-[10px] font-medium uppercase tracking-wider text-ink-3">
          {style.label}
        </span>
        {score !== undefined && (
          <span className="ml-auto text-[11px] font-medium text-ink-2 tnum">
            {(score * 100).toFixed(0)}%
          </span>
        )}
      </div>
      <div
        className={`text-[12.5px] leading-snug ${kind === "negative" ? "text-ink-3" : "text-ink"}`}
      >
        {label}
      </div>
      <Handle type="source" position={Position.Left} className="!opacity-0" />
    </div>
  );
}

const nodeTypes = { evidence: EvidenceNode };

/** The persisted evidence DAG: symptom ← hypotheses ← signals, ruled-out dashed. */
export default function EvidenceGraph({
  incident,
  analysis,
}: {
  incident: IncidentDetail;
  analysis: Analysis;
}) {
  const flow = useMemo(() => {
    const { nodes, edges } = buildEvidenceGraph(incident, analysis);
    return {
      nodes: nodes.map((node) => ({
        id: node.id,
        type: "evidence",
        position: { x: node.x, y: node.y },
        data: { label: node.label, kind: node.kind, score: node.score },
      })),
      edges: edges.map((edge) => ({
        id: edge.id,
        source: edge.source,
        target: edge.target,
        animated: !edge.dimmed,
        style: {
          stroke: edge.dimmed ? color.hairlineStrong : color.brand,
          strokeWidth: edge.dimmed ? 1 : 1.5,
          strokeDasharray: edge.dimmed ? "4 4" : undefined,
          opacity: edge.dimmed ? 0.7 : 0.85,
        },
      })),
    };
  }, [incident, analysis]);

  return (
    <>
      {/* The DAG is the product's receipt for its conclusion — a canvas alone
          would put that evidence out of reach of a screen reader entirely. */}
      <ol className="sr-only">
        <li>Evidence graph for {incident.title}.</li>
        {flow.nodes.map((node) => {
          const data = node.data as NodeData;
          return (
            <li key={node.id}>
              {(KIND[data.kind] ?? KIND.evidence).label}: {data.label}
              {data.score !== undefined && ` — score ${(data.score * 100).toFixed(0)}%`}
            </li>
          );
        })}
      </ol>
      <Card className="h-[420px] overflow-hidden" aria-hidden>
        <ReactFlow
          nodes={flow.nodes}
          edges={flow.edges}
          nodeTypes={nodeTypes}
          fitView
          fitViewOptions={{ padding: 0.18 }}
          proOptions={{ hideAttribution: true }}
          nodesDraggable={false}
        >
          <Background color={color.hairlineStrong} gap={22} size={1} />
        </ReactFlow>
      </Card>
    </>
  );
}
