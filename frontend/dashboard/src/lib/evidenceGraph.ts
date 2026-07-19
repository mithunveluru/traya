import type { Analysis, IncidentDetail } from "../api";

export interface EvidenceGraphNode {
  id: string;
  label: string;
  kind: "symptom" | "candidate" | "evidence" | "negative";
  x: number;
  y: number;
  score?: number;
}

export interface EvidenceGraphEdge {
  id: string;
  source: string;
  target: string;
  dimmed: boolean;
}

/**
 * The persisted evidence DAG (symptom ← candidates ← evidence) laid out in
 * three columns; negative evidence hangs off the symptom, greyed.
 */
export function buildEvidenceGraph(
  incident: IncidentDetail,
  analysis: Analysis,
): { nodes: EvidenceGraphNode[]; edges: EvidenceGraphEdge[] } {
  const nodes: EvidenceGraphNode[] = [];
  const edges: EvidenceGraphEdge[] = [];
  nodes.push({ id: "symptom", label: incident.title, kind: "symptom", x: 0, y: 0 });

  let evidenceRow = 0;
  analysis.candidates.forEach((candidate, index) => {
    const id = `cand-${index}`;
    nodes.push({
      id,
      label: candidate.scored.candidate.description,
      kind: "candidate",
      x: 340,
      y: index * 150,
      score: candidate.normalizedScore,
    });
    edges.push({ id: `${id}-symptom`, source: id, target: "symptom", dimmed: false });
    candidate.scored.evidence.forEach((evidence, evidenceIndex) => {
      const evidenceId = `ev-${index}-${evidenceIndex}`;
      nodes.push({
        id: evidenceId,
        label: evidence.description,
        kind: "evidence",
        x: 700,
        y: evidenceRow * 90,
      });
      evidenceRow += 1;
      edges.push({ id: `${evidenceId}-${id}`, source: evidenceId, target: id, dimmed: false });
    });
  });

  analysis.negativeEvidence.forEach((negative, index) => {
    const id = `neg-${index}`;
    nodes.push({
      id,
      label: negative.description,
      kind: "negative",
      x: 340,
      y: analysis.candidates.length * 150 + 60 + index * 90,
    });
    edges.push({ id: `${id}-symptom`, source: id, target: "symptom", dimmed: true });
  });

  return { nodes, edges };
}
