import { useEffect, useMemo, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { Background, Handle, Position, ReactFlow, type NodeProps } from "@xyflow/react";
import { api, type IncidentDetail, type TimelineEvent } from "../api";
import { RoleChip, SeverityBadge } from "../components/badges";
import { buildEvidenceGraph } from "../lib/evidenceGraph";
import { shortTime } from "../lib/format";

type EvidenceNodeData = { label: string; kind: string; score?: number };

function EvidenceNode({ data }: NodeProps) {
  const { label, kind, score } = data as EvidenceNodeData;
  const styles: Record<string, string> = {
    symptom: "border-red-700 bg-red-950/40 text-red-200",
    candidate: "border-amber-700 bg-amber-950/30 text-amber-100",
    evidence: "border-neutral-700 bg-neutral-900 text-neutral-300",
    negative: "border-neutral-800 bg-neutral-950 text-neutral-600 border-dashed",
  };
  return (
    <div className={`max-w-72 rounded border px-3 py-2 text-xs ${styles[kind]}`}>
      <Handle type="target" position={Position.Right} className="opacity-0" />
      {label}
      {score !== undefined && (
        <span className="ml-1 text-[10px] text-neutral-500">({(score * 100).toFixed(0)}%)</span>
      )}
      <Handle type="source" position={Position.Left} className="opacity-0" />
    </div>
  );
}

const nodeTypes = { evidence: EvidenceNode };

/** Hero page: the conclusion first, receipts one glance below (never a wall of graphs). */
export default function IncidentDetails() {
  const { id } = useParams<{ id: string }>();
  const [incident, setIncident] = useState<IncidentDetail | null>(null);
  const [timeline, setTimeline] = useState<TimelineEvent[]>([]);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!id) {
      return;
    }
    api.incident(id).then(setIncident).catch((e) => setError(String(e)));
    api.timeline(id).then((response) => setTimeline(response.events)).catch(() => {});
  }, [id]);

  const evidenceFlow = useMemo(() => {
    if (!incident?.analysis) {
      return null;
    }
    const { nodes, edges } = buildEvidenceGraph(incident, incident.analysis);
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
        style: { stroke: edge.dimmed ? "#404040" : "#b45309", strokeDasharray: edge.dimmed ? "4" : undefined },
      })),
    };
  }, [incident]);

  if (error) {
    return <p className="text-sm text-red-400">{error}</p>;
  }
  if (!incident) {
    return <p className="text-sm text-neutral-500">Loading incident…</p>;
  }
  const analysis = incident.analysis;
  return (
    <div className="flex flex-col gap-6">
      <section className="rounded border border-neutral-800 bg-neutral-900 p-5">
        <div className="flex flex-wrap items-center gap-3">
          <SeverityBadge severity={incident.severity} />
          <h1 className="text-lg font-semibold">{incident.title}</h1>
          <span className="text-xs uppercase tracking-wider text-neutral-500">{incident.status}</span>
          <span className="ml-auto text-xs text-neutral-500">onset {shortTime(incident.onset_at)}</span>
        </div>
        <div className="mt-2 flex flex-wrap items-center gap-2 text-sm">
          {incident.affected_services.map((service) => (
            <span key={service.name} className="flex items-center gap-1.5">
              <span className="text-neutral-300">{service.name}</span>
              <RoleChip role={service.role} />
            </span>
          ))}
        </div>
        {analysis ? (
          <p className="mt-3 text-base text-amber-200">
            {analysis.topHypothesis}
            <span className="ml-2 text-sm text-neutral-400">
              — {analysis.competingHypotheses ? "competing hypotheses" : "confidence"}{" "}
              {analysis.confidenceLabel} ({analysis.confidence})
            </span>
          </p>
        ) : (
          <p className="mt-3 text-sm text-neutral-500">Analysis pending…</p>
        )}
        <div className="mt-4 flex gap-3 text-sm">
          <Link to={`/incidents/${id}/rca`} className="text-amber-500 hover:underline">
            root cause analysis →
          </Link>
          <Link to={`/incidents/${id}/replay`} className="text-amber-500 hover:underline">
            timeline replay →
          </Link>
        </div>
      </section>

      {evidenceFlow && (
        <section>
          <h2 className="mb-2 text-xs font-semibold uppercase tracking-widest text-neutral-500">
            Evidence graph — symptom ← candidates ← signals (negative evidence dashed)
          </h2>
          <div className="h-[26rem] rounded border border-neutral-800">
            <ReactFlow
              nodes={evidenceFlow.nodes}
              edges={evidenceFlow.edges}
              nodeTypes={nodeTypes}
              fitView
              proOptions={{ hideAttribution: true }}
              colorMode="dark"
            >
              <Background color="#262626" />
            </ReactFlow>
          </div>
        </section>
      )}

      <section>
        <h2 className="mb-2 text-xs font-semibold uppercase tracking-widest text-neutral-500">
          Timeline
        </h2>
        <ol className="flex flex-col gap-1 text-sm">
          {timeline.map((event) => (
            <li key={event.seq} className="flex gap-3 rounded px-3 py-1.5 odd:bg-neutral-900/60">
              <span className="w-20 shrink-0 text-neutral-500">{shortTime(event.ts)}</span>
              <span className="w-16 shrink-0 text-xs font-semibold uppercase text-amber-600">
                {event.type}
              </span>
              <span className="w-24 shrink-0 truncate text-neutral-400">{event.service ?? "—"}</span>
              <span className="text-neutral-300">{event.detail}</span>
            </li>
          ))}
        </ol>
      </section>
    </div>
  );
}
