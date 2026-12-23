# Traya — Architecture

**Intelligent Observability & Incident Intelligence Platform**

Status: `Approved — source of truth` · Owner: Platform/Observability · Audience: engineers, contributors

> This document is the finalized architecture. It records **decisions already made**, not options to revisit. Changes go through an ADR (Appendix A) and a PR against this file.

---

## 1. System Overview

### 1.1 What Traya is

Traya is a generic, production-inspired observability platform that ingests telemetry (metrics, logs, traces, and change events) from any instrumented service, correlates those signals, automatically detects incidents, reconstructs the failure timeline, and produces **explainable, evidence-backed root-cause hypotheses** with a confidence score.

FluxLimit, FlowSight, and ClearClause are its first telemetry sources — but they are **examples**, not couplings. Any service that speaks OpenTelemetry integrates the same way. Traya never contains project-specific logic.

### 1.2 The problem it solves

Distributed systems are not short on data — they are short on **answers**. When something degrades, an on-call engineer must manually answer six questions under pressure: *what failed, when did it start, what changed, which service is the source, what's the evidence, how confident am I?* Every existing stack (Prometheus, Grafana, Loki, Tempo, Jaeger) can *show* the data to answer these; **none of them answer the questions**. They render; the human correlates.

Traya mechanizes that correlation for the common cases. The scarce resource it optimizes is **engineer time-to-understanding**, not data volume.

### 1.3 Why simple monitoring dashboards are insufficient

A dashboard is **pull**: a human forms a hypothesis by choosing a panel. It shows *that* a metric moved, never *why*, never *which service is the source vs. a victim*, and never *what changed just before*. It requires the engineer to already suspect the answer to find it.

| Traditional monitoring says | Traya says |
|---|---|
| "checkout latency is high" | "checkout latency is high **because** payment-service v2.3.1 (deployed 10:00) exhausted its DB connection pool; checkout is a **victim**, payment is the **source**; evidence: pool-pending z=+7, DB latency z=+5, errors localized to the payment→db span; CPU normal (rules out saturation); **confidence: high (0.92)**." |

### 1.4 Key capabilities

- **Vendor-neutral ingestion** via OpenTelemetry (OTLP), plus Prometheus remote-write as a legacy adapter.
- **Unified telemetry store** so metrics, logs, and traces are queryable in one engine (correlation is one query domain, not three).
- **Change-aware correlation** — deploys/config/infra events are first-class inputs; "what changed" is a primary signal.
- **Topology-aware causality** — a live dependency graph (inferred from traces) distinguishes fault **source** from **victim**.
- **Automatic incident detection** — rules + robust statistics (no ML in the critical path).
- **Explainable RCA** — every conclusion ships an evidence chain and an honest confidence score.
- **Timeline reconstruction & replay** — the true onset (change-point), not the alert time, with a scrubbable multi-signal replay.
- **Graceful degradation** — losing the intelligence tier degrades Traya to plain (still-working) monitoring.

---

## 2. Architecture Overview

### 2.1 High-level architecture

```mermaid
flowchart TB
    subgraph Sources["Instrumented Services (any language)"]
        A1["FluxLimit"]
        A2["FlowSight"]
        A3["ClearClause"]
        A4["future services"]
    end
    OTC["OpenTelemetry Collector\n(agent + gateway)"]
    GW["Telemetry Gateway\n(WebFlux: auth, validate, normalize, dedup)"]
    K[("Kafka — event backbone / source of truth")]
    SP["Stream Processor\n(consumers: store writes, rollups, trace assembly, detector windows)"]
    subgraph Storage["Storage Layer"]
        CH[("ClickHouse\nmetrics · logs · traces · events")]
        PG[("PostgreSQL\ncontrol plane: services, incidents, evidence, analysis")]
        RD[("Redis\nhot windows · dedup · baselines · graph cache")]
    end
    subgraph Intel["Intelligence Layer (modular monolith)"]
        DET["Detection"]
        DEP["Dependency Graph"]
        COR["Correlation"]
        RCA["RCA / Ranking"]
        TL["Timeline"]
    end
    API["Query API / BFF\n(REST + WebSocket)"]
    UI["Dashboard (React)"]

    Sources --> OTC --> GW --> K --> SP
    SP --> CH
    SP --> RD
    SP -- "signal events" --> DET
    DET -- "incident.opened" --> COR
    COR --> DEP
    COR --> RCA
    RCA --> PG
    TL --> PG
    DEP --> PG
    COR -.reads.-> CH
    COR -.reads.-> RD
    API --> CH
    API --> PG
    API --> Intel
    UI --> API
```

### 2.2 Data flow

```mermaid
flowchart LR
    subgraph Ingest["Ingest paths (async, high volume)"]
        M["metrics"] --> GWm["Gateway"] --> KM["Kafka: metrics.events"] --> CHm[("ClickHouse")]
        L["logs"] --> GWl["Gateway"] --> KL["Kafka: logs.events"] --> CHl[("ClickHouse")]
        T["traces"] --> GWt["Gateway"] --> KT["Kafka: traces.events"] --> TA["trace assembly"] --> CHt[("ClickHouse")]
        E["change events"] --> APIe["POST /events"] --> KE["Kafka: change.events"] --> PGe[("Postgres")]
    end
```

```mermaid
flowchart LR
    subgraph Analysis["Incident analysis flow (async, low volume, event-triggered)"]
        D["Detector fires"] --> IO["incident.opened event"]
        IO --> C["Correlation: read blast window (ClickHouse+Redis)"]
        C --> CG["Candidate generation (changes, metrics, traces, infra)"]
        CG --> S["Scoring + evidence collection"]
        S --> R["RCA ranking + confidence"]
        R --> P[("Persist Incident + Evidence → Postgres")]
        P --> WS["WebSocket push → Dashboard"]
    end
```

**Metrics flow:** source → collector → gateway → `metrics.events` → stream-processor batches into ClickHouse + updates Redis detector windows.
**Logs flow:** same path via `logs.events`; `trace_id` on error logs is the join key to traces.
**Traces flow:** keyed by `trace_id` (all spans of a trace on one partition, in order) → assembled into traces → ClickHouse; also emits dependency-edge observations.
**Incident analysis flow:** detector → `incident.opened` → correlation reads the blast window → candidates scored → RCA persisted → pushed live to the UI.

### 2.3 Component boundaries, communication, sync/async

Four **deployables** (not one per box above — the five "engines" are *modules* inside the intelligence deployable; see §5):

| Deployable | Responsibility | State | Scales on |
|---|---|---|---|
| `telemetry-gateway` | terminate OTLP, auth, validate, normalize, dedup-key, produce to Kafka | stateless | ingest throughput / Kafka producer lag |
| `stream-processor` | Kafka consumers → ClickHouse writes, rollups, trace assembly, detector windows | offsets only | Kafka partition count |
| `intelligence` | detection · dependency · correlation · rca · timeline (modules behind interfaces) | detector state in Redis, graph in memory, writes control plane | incident concurrency (vertical-first) |
| `api-bff` | query fan-out, WebSocket push, auth | stateless | query concurrency |

**Governing rule:** *everything on the ingest and analysis paths is asynchronous and replayable; only the human-facing query path is synchronous.*

**Running intelligence with N replicas.** Each of its three workloads is replica-safe by a different mechanism, and the distinction matters:

| Workload | Mechanism | Why |
|---|---|---|
| RCA analysis, change events (Kafka consumers) | shared consumer group | work partitions; analysing different incidents in parallel is a feature |
| Dependency graph (Kafka consumer) | fresh group per boot, replay from earliest | every replica needs the *whole* graph, not a partition of it; a promoted follower is already warm |
| Detection, stale-firing sweep, edge snapshot (`@Scheduled`) | **single owner via advisory lock** (ADR-9) | duplicate execution would open duplicate incidents |

Per-series detector state (`SeriesState`) lives in Redis rather than the evaluating process, so a pending `FOR` window is completed by whichever replica holds the lease next. It is derived data with a durable source, so losing it costs one sustain window of delay, never an incident.

| Interaction | Pattern | Why |
|---|---|---|
| Source → Traya | async (OTLP → Kafka) | sources must never block on Traya |
| Gateway → processing | async (Kafka) | decouple ingest spikes from write throughput; replay on failure |
| Detection → correlation | async (event) | RCA is expensive and bursty; must not stall detection |
| Correlation → stores | sync reads, sync Postgres writes | analysis is transactional; needs read-your-writes on the Incident |
| UI → API | sync REST + async WebSocket | REST for query/CRUD; WebSocket to push live incidents |

---

## 3. Core Components

### 3.1 Telemetry Gateway

**Responsibilities:** telemetry ingestion (OTLP/gRPC + HTTP), authentication (per-tenant), schema validation, normalization to Traya's canonical `Signal` model, deterministic idempotency-key assignment, and publishing to Kafka.

- **Inputs:** metrics, logs, traces (OTLP); change events via `POST /api/v1/events`; Prometheus remote-write (legacy adapter).
- **Outputs:** normalized, tenant-tagged, schema'd telemetry events on Kafka topics.
- **Design notes:** WebFlux/Reactor for reactive backpressure — absorb bursts, produce to Kafka at Kafka's pace; **load-shed** (drop lowest-value signal first) before OOM; never block the source. Stateless → horizontally scaled.

### 3.2 Event Streaming Layer (Kafka)

**Responsibilities:** the durable, replayable backbone and the system's in-flight source of truth. Every derived store is a materialized view rebuildable by replaying topics.

- **Topics:** `metrics.events`, `logs.events`, `traces.events`, `change.events`, `incidents.events`, `traya.dlq.*`.
- **Partition strategy:** traces keyed by `trace_id` (one trace = one partition, ordered — no cross-partition shuffle to assemble); metrics keyed by `tenant:service:metric`; logs/events by `tenant:service`. Never key by unbounded cardinality (avoids partition skew).
- **Ordering guarantees:** per-key ordering within a partition (sufficient — we need per-series and per-trace order, not global order).
- **Retries:** producer retries with idempotent-producer semantics; consumer retries with exponential backoff + jitter.
- **Dead-letter handling:** un-parseable/poison records → `traya.dlq.*` with the error, alerted on, never blocking the stream. Retention: raw signals 3–7d, change events 30d (precious), incidents 90d, DLQ 14d.

### 3.3 Correlation Engine (intelligence module)

**Responsibilities:** given a detected symptom, generate candidate causes from everything that changed in a blast window, collect evidence, and score each candidate. This is the component that earns the word "intelligent."

- **Correlation windows:** lookback 10–15 min (adaptive to 30), settle ~2 min; anchored on **detected onset**, not alert time.
- **Algorithm:** candidate generation from (1) change events near the symptom in the dependency graph, (2) anomalous metrics on the service + its 2-hop dependency closure, (3) error/slow trace spans (which hop broke), (4) infra events; then score each.
- **Scoring approach (heuristic, versioned, tunable):**
  `score = w_t·Temporal(Δt) + w_g·Topological(hops) + w_s·Strength(z) + w_d·Directionality(up/down)`
  with initial `w_t=0.35, w_g=0.25, w_s=0.20, w_d=0.20`. Temporal rewards "just before onset" and penalizes "after"; Directionality favors **upstream** candidates (plausible source) over **downstream** (likely victim). **Negative evidence** (e.g. "CPU normal") is first-class and rules out hypotheses.

### 3.4 Incident Engine (intelligence module)

**Responsibilities:** decide "this is an incident," classify severity, and group related signals/services into one incident (kill alert storms).

- **Detection:** rule-based (high-precision, human-authored YAML rules with `FOR` sustain clauses) **+** robust statistics (median+MAD baselines, robust z-score, EWMA trend, seasonality guard). No ML on day one. Per-series state is held behind `SeriesStateStore` (Redis) and advances only after its side effect is durable — a breach that fails to persist keeps its original onset and re-fires next tick, so a store outage delays an incident rather than dropping it.
- **Severity:** from signal magnitude × blast radius (how many services/SLOs affected).
- **Human lifecycle:** acknowledge, assign, annotate, resolve and reopen are responder actions, each one transaction over state + timeline + outbox. Repeating a transition is a no-op, so a double-clicked acknowledge pages nobody twice. Acknowledgement is a column pair, not a status — an incident is analysed *and* acknowledged, and collapsing both into `status` would lose one.
- **Grouping / de-dup:** a service already `open` attaches new signals rather than spawning duplicates; correlated cross-service incidents in a window collapse into one incident with multiple affected services (roles: source/victim).

### 3.5 Dependency Graph Engine (intelligence module)

**Responsibilities:** automatic service discovery and dependency mapping from traces, plus health propagation.

- **Discovery:** every trace is a live sample of "who calls whom"; the stream-processor extracts `caller→callee` edges; the engine aggregates them into a weighted, decaying graph (nodes = services + inferred resources like DBs/caches/queues).
- **Storage:** in-memory adjacency list (read path for correlation) snapshotted to Postgres (`service_edges`), rebuildable from `traces.events`. **Neo4j deferred** — the graph is small (10²–10³ nodes); swap behind the `DependencyGraph` interface if scale demands.
- **Health propagation:** per-node/edge rolling health (error + latency vs. baseline) colors the UI **and** feeds correlation's directionality term (unhealthy upstream = suspect; unhealthy downstream = victim).

### 3.6 Root Cause Analysis Engine (intelligence module)

**Responsibilities:** turn scored candidates into the human-facing conclusion — evidence collection, root-cause ranking, confidence scoring, explainability.

- **Ranking:** aggregate each candidate's weighted evidence, normalize across candidates, apply a **separation factor** (gap to #2) so tight races are reported as "competing hypotheses," not false certainty.
- **Confidence:** an **honest heuristic score, not a calibrated probability** — the UI frames it as "Confidence: High (0.92)" with evidence, never "92% probability." An engineer-feedback loop (`rca_feedback`) calibrates weights over time (logistic regression) and unlocks later ML.
- **Explainability:** every conclusion persists an **evidence DAG** (`symptom ← candidate ← signals`, including negative evidence) rendered in the UI. No conclusion without inspectable receipts.

### 3.7 Dashboard

**Responsibilities:** visualization, incident investigation, and service-health at-a-glance — **conclusion-first**, evidence one click away (never opens on a wall of raw graphs).

- **Pages:** System Overview, Service Dependency Graph (React Flow), Incident Details (evidence graph), Root Cause Analysis (ranked hypotheses + feedback), Timeline Replay (D3 synchronized multi-lane scrubber).
- **UX:** dark-mode default (night on-call), deep-linkable incident URLs (paste in Slack), WebSocket live updates.

---

## 4. Technology Decisions

Format: **choice → alternatives → tradeoff accepted.** These are settled; changes require an ADR.

### Backend

- **Java 21 + Spring Boot 3.** Team leverage (FluxLimit/FlowSight are Spring); virtual threads make blocking query fan-out cheap. *Alt:* Go (lighter), Rust (fastest, slowest to build). *Tradeoff:* higher baseline memory — accepted for velocity + skills reuse.
- **Spring WebFlux (gateway only).** The ingest edge is I/O-bound fan-in; Reactor backpressure maps onto "absorb bursts, produce at Kafka's pace." *Tradeoff:* reactive code is harder to debug — confined to the gateway; the rest is MVC + virtual threads.
- **Kafka.** Partitioned, replayable, ordered-per-key log = the ingest+replay model exactly. *Alt:* Redpanda (simpler ops — the fallback), Pulsar, NATS JetStream. *Tradeoff:* operationally heavy — worth it for the backbone.
- **PostgreSQL (control plane).** Relational, transactional, strongly consistent — the boring correct choice for services/incidents/evidence/analysis. *Alt:* none serious for this role.
- **Redis (hot state).** Sub-ms detector windows, dedup sets, baselines, graph cache; reuses FluxLimit's Redis muscle. *Tradeoff:* not durable — fine, all of it is derivable from Kafka.

### Observability

- **OpenTelemetry — non-negotiable.** One vendor-neutral wire format (OTLP) for all three signals **with context propagation** (trace/span IDs) — the thing that makes cross-signal correlation possible. *Alt:* vendor agents (lock-in), Micrometer-only (metrics only).
- **ClickHouse — primary telemetry store** (metrics/logs/traces/events in one engine). Columnar, fast on time-window analytical scans over high-cardinality data, cheap compression; correlation becomes one query domain. *Alt:* TimescaleDB (easier, weaker at high-cardinality analytics — the low-ops fallback), Elasticsearch (great logs, costly, poor metrics). *Tradeoff:* not transactional (append-only, `ReplacingMergeTree` dedup) — fine for telemetry.
- **Prometheus / Grafana / Loki / Tempo — meta-observability + adapters, not primary stores.** Prometheus + Grafana monitor **Traya itself** (separate path — you can't rely on a down system to report itself down). Prometheus remote-write is accepted as a legacy *input* adapter. Loki/Tempo are optional; we deliberately keep **one** analytical store so correlation isn't fragmented across three query engines.

### Frontend

- **React 19 + TypeScript + Tailwind v4** — team standard, fast. **shadcn/ui on Radix** — components are vendored into the repo and owned there, so accessibility primitives (focus trap, roving focus, aria wiring) are not re-derived by hand while the visual layer stays entirely ours; variants are expressed with **class-variance-authority**, class conflicts resolved with **tailwind-merge**. **React Flow** — the dependency and evidence graphs are node-edge canvases. **visx** — standard metric panels. **D3.js** — the bespoke synchronized timeline/replay only, where the interaction is custom enough that a charting library would be fought rather than used. **TanStack Query** for server state, **TanStack Table** for dense tabular views, **React Hook Form + Zod** for validated forms, **Framer Motion** where an interaction needs exit animation that CSS cannot express.
  - *Tradeoff:* this is a larger dependency surface than the original React/Tailwind/D3 trio, and it moved the client bundle from ~151 kB to ~205 kB gzipped. Accepted deliberately for accessibility correctness and consistency across a growing component set; the mitigation is route-level code splitting (see Performance).

### Infrastructure

- **Docker Compose (local), Kubernetes (prod), Terraform (provisioning).** One-command local stack; HPA for stateless tiers, StatefulSets (or managed) for stores; reproducible substrate. Standard, defensible, hireable-for.

---

## 5. Repository Structure

A **monorepo** — services share schemas, the `telemetry-model` library, and CI; polyrepo would desync the contracts.

```
traya/
├── libs/
│   ├── telemetry-model/        # canonical Signal types, idempotency keys (the spine)
│   ├── schema/                 # Avro/protobuf topic schemas + registry client
│   └── common-security/        # tenant auth (JWT/mTLS) helpers
├── services/
│   ├── telemetry-gateway/      # WebFlux; OTLP intake → validate/normalize → Kafka
│   ├── stream-processor/       # Kafka consumers → ClickHouse writes, rollups,
│   │                           #   trace assembly, detector windows (Redis)
│   ├── intelligence/           # modular monolith — the five "engines" as modules:
│   │   ├── detection/          #   rules + statistical anomaly detection
│   │   ├── dependency/         #   graph build/update + health scoring
│   │   ├── correlation/        #   candidate generation + evidence
│   │   ├── rca/                #   scoring, ranking, confidence, explanation
│   │   └── timeline/           #   event ordering + timeline/replay assembly
│   └── api-bff/                # REST + WebSocket; query fan-out; auth
├── frontend/
│   └── dashboard/              # React/TS/Tailwind; React Flow + D3
├── infrastructure/
│   ├── docker/                 # Dockerfiles + docker-compose.yml (full local stack)
│   ├── kubernetes/             # Helm charts: Deployments, StatefulSets, HPA, Ingress
│   └── terraform/              # cloud substrate: managed K8s, object store, DNS, secrets
├── contracts/                  # OpenAPI + consumer-driven contract tests (Pact)
└── docs/                       # ARCHITECTURE.md (this), ADRs, runbooks
```

**Module responsibilities.** `telemetry-model` is the spine — every service depends on it, so a schema change is one PR, one blast radius. `intelligence/*` are Gradle sub-modules with **interfaces at their boundaries** (`DependencyGraph`, `CorrelationEngine`, `RootCauseRanker`) — wired in-process today, each interface a future service boundary. **Why the intelligence tier is one deployable:** correlation/RCA/dependency are chatty and share a rich in-memory world-model; incident *volume* is low (tens/day), it's *analysis depth* that's expensive, and depth scales vertically. Splitting on day one trades method calls for RPCs and distributed transactions for zero scaling benefit. **Documented split-point:** extract `dependency` or `rca` when the graph outgrows one process's memory or RCA needs a GPU/ML runtime the rest doesn't.

---

## 6. Data Architecture

Two stores, two jobs: **Postgres = control plane** (relational, transactional, strongly consistent), **ClickHouse = telemetry** (append-only, analytical).

### 6.1 Entities & relationships

```mermaid
erDiagram
    tenants ||--o{ services : has
    tenants ||--o{ incidents : has
    services ||--o{ deployments : has
    services ||--o{ events : emits
    incidents ||--o{ incident_services : affects
    services ||--o{ incident_services : in
    incidents ||--o{ incident_events : timeline
    incidents ||--o{ analysis_results : produces
    analysis_results ||--o{ evidence : supported_by
    incidents ||--o{ rca_feedback : rated_by
    services ||--o{ service_edges : caller
```

| Entity | Store | Purpose |
|---|---|---|
| **Service** | Postgres | discovered/registered service, environment, tenant |
| **Deployment / Event** | Postgres | change log — the #1 correlation input; `event_type ∈ deploy\|config\|infra\|flag\|app` |
| **Telemetry Event** | ClickHouse | raw metrics/logs/traces (`ReplacingMergeTree`, dedup on idempotency key) |
| **Incident** | Postgres | status, severity, **onset_at** (detected, not alert time), affected services |
| **Evidence** | Postgres | typed evidence rows (`change\|metric\|trace\|infra\|negative`) with weight + ref |
| **Root Cause Analysis** | Postgres | `analysis_results`: ranked candidates JSON + `engine_version` |
| **Annotation** | Postgres | `incident_annotations`: responder notes beside the machine timeline |
| **Service Owner** | Postgres | `service_owners`: who a notification routes to, who a postmortem asks |
| **Outbox Event** | Postgres | `incident_outbox`: the lifecycle event, written in the transaction it describes |
| **Webhook / Delivery** | Postgres | `webhooks` endpoints and `webhook_deliveries` attempts, errors and outcomes |
| **Suppression** | Postgres | `suppressions`: maintenance windows that silence notification, not detection |

### 6.2 Storage, indexing, retention decisions

- **ClickHouse `ORDER BY (tenant_id, service_name, name, ts)`** — makes "this series in this window" a contiguous range scan; `LowCardinality` columns keep it tiny. Tenant prefix = free tenant isolation on every query.
- **Postgres indexes:** `events(tenant_id, service_id, occurred_at)` (correlation lookups), `incidents(tenant_id, status, onset_at)` (dashboard lists), `incident_events(incident_id, ts)` (timeline).
- **Idempotency:** deterministic keys everywhere; ClickHouse `ReplacingMergeTree` + Postgres upserts on natural keys → re-delivery is a no-op.
- **Retention:** raw telemetry 7–30d in ClickHouse with rollups (materialized views) for longer trends; change events long-lived (precious, low volume); incidents + evidence 90d+ (audit + calibration corpus).

---

## 7. API Architecture

REST for query/CRUD, WebSocket for live push, Kafka event contracts internally. All endpoints **tenant-scoped from the auth token, never the URL**. Versioned under `/api/v1`.

### 7.1 External APIs

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/v1/incidents` | list (filter: status, severity, service, time) |
| GET | `/api/v1/incidents/{id}` | detail + latest analysis |
| GET | `/api/v1/incidents/{id}/timeline` | event-sourced timeline |
| GET | `/api/v1/incidents/{id}/replay` | aligned multi-signal frames |
| POST | `/api/v1/incidents/{id}/feedback` | RCA feedback (calibration) |
| POST | `/api/v1/incidents/{id}/ack` · `/assign` · `/resolve` · `/reopen` | lifecycle transitions (responder) |
| GET/POST | `/api/v1/incidents/{id}/annotations` | responder notes |
| GET | `/api/v1/incidents/{id}/postmortem` | generated postmortem (`text/markdown`) |
| GET/PUT | `/api/v1/services/{name}/owner` | service ownership (admin to set) |
| GET/POST/DELETE | `/api/v1/webhooks` | notification endpoints (admin) |
| GET/POST/DELETE | `/api/v1/suppressions` | maintenance windows |
| GET | `/api/v1/deliveries` | delivery ledger |
| GET | `/api/v1/services` | discovered services + health |
| GET | `/api/v1/services/{id}/health` | rolling health + key signals |
| GET | `/api/v1/dependencies` | dependency graph (nodes + edges) |
| POST | `/api/v1/events` | ingest a change event (deploy hook, CI, flag) |
| WS | `/api/v1/stream/incidents` | live incident open/update push |

### 7.2 Examples

`GET /api/v1/incidents?status=open&severity=high`
```json
{ "data": [ {
  "id": "inc_8842", "title": "checkout latency degradation",
  "status": "analyzed", "severity": "high", "onset_at": "2025-01-16T10:02:00Z",
  "affected_services": [ {"name":"checkout","role":"victim"},
                         {"name":"payment-service","role":"source"} ],
  "top_hypothesis": "payment-service DB pool exhaustion (deploy v2.3.1)",
  "confidence": 0.92
} ], "page": {"cursor":"eyJvIjoxMH0","has_more":false} }
```

`GET /api/v1/services/svc_payment/health`
```json
{ "service":"payment-service","health":0.41,"status":"degraded",
  "signals":{"p99_ms":2870,"error_rate":0.061,"db_pool_pending":18},
  "open_incidents":["inc_8842"] }
```

`GET /api/v1/incidents/inc_8842/timeline`
```json
{ "incident_id":"inc_8842","events":[
  {"seq":1,"ts":"10:00:00Z","type":"change","service":"payment-service","detail":"deploy v2.3.1"},
  {"seq":2,"ts":"10:01:10Z","type":"signal","service":"payment-service","detail":"db.pool.pending z=+4"},
  {"seq":3,"ts":"10:02:00Z","type":"onset","service":"checkout","detail":"p99 change-point"},
  {"seq":4,"ts":"10:04:00Z","type":"detect","service":"checkout","detail":"incident opened"},
  {"seq":5,"ts":"10:04:02Z","type":"analyze","service":"payment-service","detail":"RCA confidence 0.92"} ] }
```

`POST /api/v1/events` (deploy webhook — how change-awareness is fed)
```json
// request
{ "service":"payment-service","event_type":"deploy","version":"2.3.1",
  "occurred_at":"2025-01-16T10:00:00Z","idempotency_key":"deploy:payment-service:2.3.1" }
// 202
{ "id":"evt_5561","status":"accepted" }
```

### 7.3 Event contracts (internal, Kafka)

Avro + Schema Registry, **backward-compatible additive-only** evolution. Breaking change ⇒ new topic version (`metrics.events.v2`) + dual-write window, never in-place. Canonical `Signal`:
```json
{ "tenant_id":"acme","service_name":"checkout","service_version":"1.42.0",
  "signal_type":"metric","name":"http.server.duration","timestamp_unix_nano":1737045600000000000,
  "value":512.0,"attributes":{"http.route":"/pay","status":"500"},
  "trace_id":"4bf92f...","idempotency_key":"acme:checkout:http.server.duration:1737045600:/pay:500" }
```

### 7.4 Error envelope (consistent everywhere)
```json
{ "error": { "code":"INCIDENT_NOT_FOUND", "message":"No incident inc_9999 for tenant acme", "request_id":"req_..." } }
```

---

## 8. Reliability Architecture

Traya watches other systems fail; it must not fail the ways it diagnoses.

| Failure mode | Handling |
|---|---|
| **High telemetry volume / spikes** | Kafka absorbs bursts; gateway **load-sheds** (lowest-value signal first) and **backpressures** (WebFlux) before OOM; producers never block sources. |
| **Duplicate events** (at-least-once) | Deterministic idempotency keys; ClickHouse `ReplacingMergeTree`; Postgres upserts → re-processing is a no-op. |
| **Missing / late telemetry** | Correlation scores on present evidence, doesn't drop candidates; late data past a window triggers **incremental re-analysis**, versioned via `analysis_results.engine_version`. |
| **Kafka failure** | Gateway buffers to bounded local disk + backpressures; prolonged outage → 503 to collector (which retries/buffers). Nothing acked-then-lost. |
| **Database failure** | Consumers pause (offsets uncommitted) → **replay on recovery**, no loss. Query path degrades to cached/last-known health. |
| **Partial outage / poison message** | Per-consumer **circuit breakers** (Resilience4j); malformed records → `traya.dlq.*` with error, alerted, never blocking the stream. |
| **Intelligence tier down** | Ingest + query keep working; incidents queue as Kafka events, analyzed on recovery — delayed RCA, not lost. |
| **Scheduler leader dies** | Its Postgres session ends, releasing the advisory lock; a follower is promoted within `lease-interval-ms` with no timeout to wait out. Detector state is in Redis, so pending sustain windows complete under the new leader instead of restarting. |
| **Notification vs. persistence** | State and its event commit in one transaction to `incident_outbox`; a relay publishes and plans afterwards. A rollback leaves no event, and a crash mid-relay replays — publishing is at-least-once, planning is idempotent behind `(webhook_id, outbox_id)`. |
| **Webhook endpoint down or slow** | Delivery is out of band, never on a request thread. Bounded exponential backoff with jitter; after `max-attempts` the delivery is marked `dead`, alerted on, and stops consuming attempts. Receivers deduplicate on `X-Traya-Delivery`, which is stable across retries. |
| **Leader partitioned but alive** | Two leaders are impossible — the lock is held by one session and Postgres grants it once. The old leader's guard re-validates its session before every run, so it stops acting the moment the session is gone. Worst case is a gap in detection, never a duplicate. |

**Cross-cutting:** retries with exponential backoff + jitter, dead-letter queues, idempotent consumers, circuit breakers on every cross-store call, **bounded queues everywhere** (backpressure never becomes OOM), and **meta-observability** — Traya exports its own health to a *separate* monitor so "Traya is down" is itself detectable.

---

## 9. Security Architecture

- **Authentication.** Ingest: **mTLS or signed tenant tokens** — every OTLP packet proves its tenant; no anonymous ingest. Human/API: **OIDC/JWT** (short-lived access + refresh).
- **Authorization.** RBAC (`viewer`/`responder`/`admin`) at api-bff. Tenant scope derives **from token claims, never the request path** — a tenant-A user cannot read tenant B.
- **API security.** Rate limiting (dogfood FluxLimit), schema/OpenAPI input validation, output encoding, request IDs, no secrets in logs.
- **Encryption.** TLS 1.3 in transit including **internal service-to-service** (zero-trust — no "internal is safe"); at-rest encryption on all store volumes.
- **Secrets management.** Vault / K8s secrets + external-secrets operator; never in env files in the repo.
- **Tenant isolation.** `tenant_id` on every row, Kafka key, and query, enforced in a repository layer that injects the filter (guards a forgotten `WHERE`); Postgres row-level security as backstop; ClickHouse tenant prefix on the sort key (free). Escalation path: per-tenant topics/databases if strong isolation is contractually required.
- **Audit.** All state-changing calls and RCA feedback audit-logged (who/what/when) — the observability platform is itself observable and accountable.
- **Dashboard session.** The JWT is held in `localStorage` — an accepted XSS-exfiltration tradeoff for an internal dashboard with a short token lifetime. Moves to in-memory tokens with silent re-auth when an OIDC issuer exists.

---

## 10. Future Evolution

Ordered by when the prerequisites (mainly a labelled-incident corpus) exist:

- **ML anomaly detection** — per-metric forecasting with residual scoring, *once* the feedback loop has produced labels. Not before: unsupervised anomaly detection with no feedback just relocates false positives.
- **Learned RCA ranking** — replace the §3.6 heuristic weights with a model trained on `rca_feedback`; only then is "confidence" a calibrated probability.
- **Predictive failure** — trend/leading-indicator models (pool saturation slope, queue-lag acceleration) to warn before breach.
- **Automatic remediation suggestions** — "roll back v2.3.1?" with a one-click action behind approval; later, guarded auto-remediation for well-understood classes.
- **Multi-tenancy hardening** — per-tenant isolation tiers, quotas, billing-grade usage metering.
- **Cloud/scale** — ClickHouse tiered storage, Kafka tiered storage, Neo4j swap if the dependency graph outgrows in-process, cross-region.
- **Cross-incident pattern mining** — "this DB-pool issue recurs on Fridays."

---

## Appendix A — Architectural Decision Records (summary)

| ADR | Decision | Rationale |
|---|---|---|
| ADR-1 | ClickHouse over TimescaleDB/Prometheus for telemetry | one analytical engine for all signals → correlation is one query domain |
| ADR-2 | Modular monolith for intelligence tier | low incident volume; depth scales vertically; avoid premature RPC |
| ADR-3 | Defer Neo4j | small graph; Postgres CTE + in-memory suffice; swap behind interface later |
| ADR-4 | Kafka as replayable source of truth | recovery = replay; derived stores are materialized views |
| ADR-5 | Statistics before ML | no labels day one; unsupervised anomaly detection relocates false positives |
| ADR-6 | Confidence = heuristic, calibrate via feedback | honesty preserves trust; fake probabilities destroy it |
| ADR-7 | Onset via change-point, not alert time | the true story starts before the alert |
| ADR-8 | Prometheus/Grafana for meta-observability only | can't rely on a down system to report itself down |
| ADR-9 | Postgres advisory lock for scheduler election, not a lease table or ZooKeeper/etcd | mutual exclusion is the database's guarantee, so there is no lease clock to tune and no split-brain window to fence; the lock releases itself when the holder's session dies. Rejected: a lease table (a paused leader can outlive its own lease), a new coordination dependency (an operational tier for one lock) |
| ADR-10 | Detector state in Redis, keyed per series, expiring when idle | scheduled work can move between replicas, so an in-process `FOR` window would be lost on every handoff and restart. State is derived from Kafka-backed windows, so Redis losing it costs one sustain window, not an incident |
| ADR-11 | Transactional outbox for incident events, not a direct Kafka publish from the transaction | Postgres and Kafka cannot commit together, so a direct publish either announces a rolled-back change or loses a committed one. The outbox makes the event as durable as the state it describes. Rejected: publishing after commit (loses the event on a crash between the two) |
| ADR-12 | Notify on lifecycle transitions only, never on signal attachment | The product claim is that one failure is one incident rather than forty alerts; notifying on every attached signal would rebuild the alert storm on the way out. `UPDATED` is recorded and published for consumers, and never delivered to a human |
| ADR-13 | One generic signed webhook, not per-vendor integrations | Slack, PagerDuty, Teams and Opsgenie all accept an HTTP POST. Owning three integrations buys nothing over owning one and a delivery ledger; on-call rotation and escalation stay with the products that already do them well |

*End of ARCHITECTURE.md*
