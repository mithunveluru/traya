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

export interface LogEntry {
  service: string;
  severity: string;
  name: string;
  body: string;
  trace_id: string | null;
  ts: string;
}

export interface ExploreWindow {
  from: string;
  to: string;
}

export interface DetectionRule {
  name: string;
  metric: string;
  z: number;
  for_seconds: number;
}

export interface Settings {
  engine_version: string;
  weights: {
    temporal: number;
    topological: number;
    strength: number;
    directionality: number;
  };
  rules: DetectionRule[];
}

export interface TraceSummary {
  trace_id: string;
  root_service: string;
  root_name: string;
  start: string;
  duration_ms: number;
  spans: number;
  services: number;
  errors: number;
}

export interface Span {
  service: string;
  name: string;
  span_id: string;
  parent_span_id: string | null;
  status: string;
  start_millis: number;
  duration_ms: number;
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

/** Drops empty filters so an unset control never narrows the query. */
function qs(params: Record<string, string | number | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== "") {
      search.set(key, String(value));
    }
  }
  const query = search.toString();
  return query ? `?${query}` : "";
}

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
  changes: (limit = 8, type?: string) =>
    get<{ data: ChangeEvent[] }>(
      `/api/v1/changes?limit=${limit}${type ? `&type=${encodeURIComponent(type)}` : ""}`,
    ),
  dependencies: () => get<{ nodes: GraphNode[]; edges: GraphEdge[] }>("/api/v1/dependencies"),
  logs: (params: {
    service?: string;
    severity?: string;
    q?: string;
    from?: string;
    to?: string;
    limit?: number;
  }) => get<{ data: LogEntry[]; window: ExploreWindow }>(`/api/v1/logs${qs(params)}`),
  settings: () => get<Settings>("/api/v1/settings"),
  traces: (params: {
    service?: string;
    status?: string;
    min_duration_ms?: number;
    from?: string;
    to?: string;
    limit?: number;
  }) => get<{ data: TraceSummary[]; window: ExploreWindow }>(`/api/v1/traces${qs(params)}`),
  trace: (traceId: string) =>
    get<{ trace_id: string; spans: Span[] }>(`/api/v1/traces/${encodeURIComponent(traceId)}`),
  metricNames: (service?: string) =>
    get<{ data: string[] }>(`/api/v1/metrics/names${qs({ service })}`),
  metricSeries: (params: { name: string; service?: string; from?: string; to?: string }) =>
    get<{
      name: string;
      series: ReplaySeries[];
      window: ExploreWindow;
      bucket_seconds: number;
    }>(`/api/v1/metrics/series${qs(params)}`),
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
