import { describe, expect, it } from "vitest";
import { buildEvidenceGraph } from "./evidenceGraph";
import type { Analysis, IncidentDetail } from "../api";

const incident = { id: "inc_1", title: "latency anomaly on checkout" } as IncidentDetail;

const analysis: Analysis = {
  engineVersion: "rca-1.0.0",
  topHypothesis: "pool exhaustion",
  confidence: 0.8,
  confidenceLabel: "High",
  competingHypotheses: false,
  candidates: [
    {
      normalizedScore: 1,
      scored: {
        candidate: {
          type: "METRIC",
          service: "payment",
          description: "pool z=+7",
          timestampMillis: 1,
        },
        score: 0.8,
        evidence: [
          { type: "METRIC", description: "pool spiked", weight: 1, ref: "r1" },
          { type: "CHANGE", description: "deploy before onset", weight: 0.6, ref: "r2" },
        ],
      },
    },
  ],
  negativeEvidence: [{ type: "NEGATIVE", description: "cpu normal", weight: 0, ref: "r3" }],
};

describe("buildEvidenceGraph", () => {
  it("builds symptom ← candidate ← evidence with negative hanging dimmed", () => {
    const { nodes, edges } = buildEvidenceGraph(incident, analysis);
    // 1 symptom + 1 candidate + 2 evidence + 1 negative
    expect(nodes).toHaveLength(5);
    expect(nodes.filter((n) => n.kind === "negative")).toHaveLength(1);
    // candidate→symptom, 2 evidence→candidate, negative→symptom
    expect(edges).toHaveLength(4);
    expect(edges.filter((e) => e.dimmed)).toHaveLength(1);
    const candidateEdge = edges.find((e) => e.source === "cand-0");
    expect(candidateEdge?.target).toBe("symptom");
  });

  it("keeps evidence rows from colliding across candidates", () => {
    const two: Analysis = {
      ...analysis,
      candidates: [analysis.candidates[0], analysis.candidates[0]],
    };
    const { nodes } = buildEvidenceGraph(incident, two);
    const evidenceYs = nodes.filter((n) => n.kind === "evidence").map((n) => n.y);
    expect(new Set(evidenceYs).size).toBe(evidenceYs.length);
  });
});
