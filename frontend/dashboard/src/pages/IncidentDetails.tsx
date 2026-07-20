import { useEffect, useMemo, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { Background, Handle, Position, ReactFlow, type NodeProps } from "@xyflow/react";
import { api, type IncidentDetail, type TimelineEvent } from "../api";
import { ErrorNote, Loading, Panel, Role, SectionTitle, Severity, Status } from "../components/ui";
import { buildEvidenceGraph } from "../lib/evidenceGraph";
import { shortTime } from "../lib/format";
import { color } from "../lib/theme";

type EvidenceNodeData = { label: string; kind: string; score?: number };

function EvidenceNode({ data }: NodeProps) {
  const { label, kind, score } = data as EvidenceNodeData;
  const styles: Record<string, string> = {
    symptom: "border-red-200 bg-red-50 text-red-900",
    candidate: "border-slate-300 bg-white text-slate-900",
    evidence: "border-slate-200 bg-white text-slate-600",
    negative: "border-dashed border-slate-200 bg-slate-50 text-slate-400",
  };
  return (
    <div className={`max-w-72 rounded-md border px-3 py-2 text-xs leading-snug ${styles[kind]}`}>
      <Handle type="target" position={Position.Right} className="opacity-0" />
      {label}
      {score !== undefined && <span className="ml-1 text-slate-400 tnum">{(score * 100).toFixed(0)}%</span>}
      <Handle type="source" position={Position.Left} className="opacity-0" />
    </div>
  );
}

const nodeTypes = { evidence: EvidenceNode };

/**
 * The investigation page. Order is deliberate: what happened, why we think so,
 * where to look next — then the receipts.
 */
export default function IncidentDetails() {
  const { id } = useParams<{ id: string }>();
  const [incident, setIncident] = useState<IncidentDetail | null>(null);
  const [timeline, setTimeline] = useState<TimelineEvent[]>([]);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!id) return;
    api
      .incident(id)
      .then(setIncident)
      .catch((e) => setError(String(e)));
    api
      .timeline(id)
      .then((r) => setTimeline(r.events))
      .catch(() => {});
  }, [id]);

  const evidenceFlow = useMemo(() => {
    if (!incident?.analysis) return null;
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
        style: {
          stroke: edge.dimmed ? color.border : color.faint,
          strokeDasharray: edge.dimmed ? "4" : undefined,
        },
      })),
    };
  }, [incident]);

  if (error) return <ErrorNote>{error}</ErrorNote>;
  if (!incident) return <Loading what="incident" />;
  const analysis = incident.analysis;

  return (
    <div className="enter flex flex-col gap-8">
      <header>
        <Link to="/" className="text-sm text-slate-500 hover:text-slate-900">
          ← Incidents
        </Link>
        <div className="mt-2 flex flex-wrap items-center gap-3">
          <Severity level={incident.severity} />
          <h1 className="text-lg font-semibold text-slate-900">{incident.title}</h1>
          <Status value={incident.status} />
          <span className="ml-auto text-sm text-slate-500 tnum">
            onset {shortTime(incident.onset_at)}
          </span>
        </div>
        <div className="mt-2 flex flex-wrap items-center gap-x-4 gap-y-1.5 text-sm">
          {incident.affected_services.map((service) => (
            <span key={service.name} className="flex items-center gap-1.5">
              <span className="text-slate-700">{service.name}</span>
              <Role role={service.role} />
            </span>
          ))}
        </div>
      </header>

      <Panel className="p-4">
        <div className="text-xs font-medium text-slate-500">Likely cause</div>
        {analysis ? (
          <>
            <p className="mt-1 text-slate-900">{analysis.topHypothesis}</p>
            <p className="mt-1 text-sm text-slate-500">
              {analysis.competingHypotheses
                ? "Competing hypotheses — the top candidates are too close to call."
                : `${analysis.confidenceLabel} confidence (${analysis.confidence}) — a heuristic score, not a probability.`}
            </p>
            <div className="mt-3 flex gap-4 text-sm">
              <Link to={`/incidents/${id}/rca`} className="text-indigo-700 hover:underline">
                Review the ranked analysis
              </Link>
              <Link to={`/incidents/${id}/replay`} className="text-indigo-700 hover:underline">
                Replay the timeline
              </Link>
            </div>
          </>
        ) : (
          <p className="mt-1 text-sm text-slate-500">Analysis pending.</p>
        )}
      </Panel>

      {evidenceFlow && (
        <section>
          <SectionTitle
            action={<span className="text-xs text-slate-400">Dashed edges were ruled out</span>}
          >
            Evidence
          </SectionTitle>
          <Panel className="h-96 overflow-hidden">
            <ReactFlow
              nodes={evidenceFlow.nodes}
              edges={evidenceFlow.edges}
              nodeTypes={nodeTypes}
              fitView
              proOptions={{ hideAttribution: true }}
            >
              <Background color={color.border} gap={20} />
            </ReactFlow>
          </Panel>
        </section>
      )}

      <section>
        <SectionTitle>Timeline</SectionTitle>
        <Panel className="overflow-hidden">
          <table className="w-full text-sm">
            <tbody>
              {timeline.map((event) => (
                <tr key={event.seq} className="border-b border-slate-100 last:border-0">
                  <td className="w-24 py-2 pl-3 align-top text-slate-500 tnum">{shortTime(event.ts)}</td>
                  <td className="w-20 py-2 align-top text-xs capitalize text-slate-500">{event.type}</td>
                  <td className="w-32 py-2 align-top text-slate-700">{event.service ?? "—"}</td>
                  <td className="py-2 pr-3 align-top text-slate-600">{event.detail}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </Panel>
      </section>
    </div>
  );
}
