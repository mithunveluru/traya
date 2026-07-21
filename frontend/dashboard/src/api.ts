// Typed client for the api-bff §7 surface. The token comes from `make token`
// and is held in localStorage; tenant scoping happens server-side from it.

export interface AffectedService {
  name: string;
  role: "source" | "victim";
}

export interface IncidentSummary {
  id: string;
  title: string;
  status: string;
  severity: "low" | "medium" | "high" | "critical";
  onset_at: string | null;
  affected_services: AffectedService[];
  top_hypothesis?: string;
  confidence?: number;
  confidence_label?: string;
}

export interface Evidence {
  type: "CHANGE" | "METRIC" | "TRACE" | "INFRA" | "NEGATIVE";
  description: string;
  weight: number;
  ref: string;
}

export interface RankedCandidate {
  scored: {
    candidate: {
      type: string;
      service: string;
      description: string;
      timestampMillis: number;
    };
    score: number;
    evidence: Evidence[];
  };
  normalizedScore: number;
}

export interface Analysis {
  engineVersion: string;
  topHypothesis: string;
  confidence: number;
  confidenceLabel: string;
  competingHypotheses: boolean;
  candidates: RankedCandidate[];
  negativeEvidence: Evidence[];
  // evidence sources that were unavailable when this ran; empty when complete
  degradedSources?: string[];
}

export interface IncidentDetail extends IncidentSummary {
  analysis?: Analysis;
  engine_version?: string;
}

export interface TimelineEvent {
  seq: number;
  ts: string;
  type: string;
  service: string | null;
  detail: string;
}

export interface ReplaySeries {
  service: string;
  name: string;
  points: [number, number][];
}

export interface Replay {
  incident_id: string;
  window?: { from: string; to: string };
  series: ReplaySeries[];
  events: TimelineEvent[];
}

export interface ServiceInfo {
  id: string;
  name: string;
  environment: string;
  health: number | null;
  status: string;
  open_incidents: string[];
}

export interface ChangeEvent {
  id: string;
  service: string;
  type: string;
  version: string | null;
  occurred_at: string;
  payload: Record<string, string>;
}

export interface GraphNode {
  name: string;
  type: "service" | "resource";
  health: number;
}

export interface GraphEdge {
  caller: string;
  callee: string;
  weight: number;
  errorRate: number;
  latencyMs: number;
  health: number;
}

export const tokenStore = {
  get: () => localStorage.getItem("traya_token"),
  set: (token: string) => localStorage.setItem("traya_token", token),
  clear: () => localStorage.removeItem("traya_token"),
};

async function get<T>(path: string): Promise<T> {
  const response = await fetch(path, {
    headers: { Authorization: `Bearer ${tokenStore.get()}` },
  });
  if (response.status === 401) {
    tokenStore.clear();
    window.location.reload();
  }
  if (!response.ok) {
    throw new Error(`${path} -> ${response.status}`);
  }
  return response.json();
}

export const api = {
  incidents: (query = "") =>
    get<{ data: IncidentSummary[]; page: { cursor: string | null; has_more: boolean } }>(
      `/api/v1/incidents${query}`,
    ),
  incident: (id: string) => get<IncidentDetail>(`/api/v1/incidents/${id}`),
  timeline: (id: string) => get<{ events: TimelineEvent[] }>(`/api/v1/incidents/${id}/timeline`),
  replay: (id: string) => get<Replay>(`/api/v1/incidents/${id}/replay`),
  services: () => get<{ data: ServiceInfo[] }>("/api/v1/services"),
  changes: (limit = 8) => get<{ data: ChangeEvent[] }>(`/api/v1/changes?limit=${limit}`),
  dependencies: () => get<{ nodes: GraphNode[]; edges: GraphEdge[] }>("/api/v1/dependencies"),
  feedback: async (id: string, verdict: string, comment: string) => {
    const response = await fetch(`/api/v1/incidents/${id}/feedback`, {
      method: "POST",
      headers: {
        Authorization: `Bearer ${tokenStore.get()}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({ verdict, comment, createdBy: "dashboard" }),
    });
    if (!response.ok) {
      throw new Error(`feedback -> ${response.status}`);
    }
  },
};
