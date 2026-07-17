# Pulse — Intelligent Observability & Incident Intelligence Platform

**Engineering Design Document**
Status: `Draft for review` · Owner: Platform / Observability · Audience: Staff+ engineers, EMs, SRE

> This is an internal-style design doc written *before* implementation. It makes decisions, states tradeoffs, and marks the seams where the design is expected to evolve. It is deliberately opinionated: where the brief lists five options, this document picks one and says why.

---

## 0. TL;DR (for the reviewer skimming this)

Pulse ingests **metrics, logs, traces, and change events** from any instrumented service via OpenTelemetry, lands them in Kafka, processes them into a queryable telemetry store (**ClickHouse**) plus a relational **control plane** (**PostgreSQL**), and runs an **intelligence tier** that does four things automation buys us over a dashboard:

1. **Detects** incidents (rules + robust statistics — not ML on day one).
2. **Correlates** the incident against everything that changed in a blast window (deploys, config, infra, upstream dependencies, resource saturation).
3. **Ranks root-cause candidates** with an explainable, weighted evidence score and a confidence number.
4. **Reconstructs a timeline** and lets engineers **replay** the incident.

The differentiator vs. Datadog-for-your-homelab is not more dashboards. It is: *given a failure, produce a ranked, evidence-backed hypothesis of the cause, automatically, in seconds.*

**Deliberate anti-scope-creep decisions:**
- We do **not** deploy five microservices. The correlation/incident/RCA/dependency logic is one *modular monolith* (the intelligence service) with clean internal seams. We document where it would split under load.
- We do **not** add Neo4j initially. Service dependency graphs are small (10²–10³ nodes). Postgres recursive CTEs + an in-memory graph handle this until they demonstrably don't.
- We do **not** put ML in the critical path. Statistics first; ML is a V3 augmentation with a labelled-incident dataset behind it.

---

## 1. Product Vision

### 1.1 What Pulse solves

When a distributed system degrades, the scarce resource is not data — it is **the engineer's time-to-understanding**. An on-call engineer at 3 a.m. is handed a page ("latency SLO breach on checkout") and must manually answer, under pressure:

1. **What** actually failed (which service, which signal)?
2. **When** did it start (not when we alerted — when the system actually turned)?
3. **What changed** just before it started?
4. **Which** service is the *source* vs. a *victim* propagating the fault?
5. **What evidence** supports that conclusion?
6. **How confident** should I be before I roll back / page another team?

Every mature observability stack (Prometheus, Grafana, Loki, Tempo, Jaeger) can *show* the data needed to answer these. **None of them answer the questions.** They render; the human correlates. Pulse's thesis is that correlation across signal types, anchored on a dependency graph and a change log, is *mechanizable* for the common cases, and that doing so automatically is worth more than another panel.

### 1.2 Why existing monitoring tools are insufficient

| Capability | Prometheus + Grafana | Datadog / New Relic | Pulse focus |
|---|---|---|---|
| Collect metrics/logs/traces | ✅ | ✅ | ✅ (via OTel, not reinvented) |
| Dashboards / ad-hoc query | ✅ | ✅ | ✅ (secondary) |
| Threshold/anomaly alerts | ✅ (basic) | ✅ | ✅ |
| **Cross-signal correlation** | ❌ (manual) | ⚠️ (partial, premium) | ✅ **core** |
| **Automatic RCA with evidence** | ❌ | ⚠️ (opaque "Watchdog" style) | ✅ **core + explainable** |
| **Change-aware causality** (deploy → symptom) | ❌ | ⚠️ | ✅ **core** |
| **Directionality** (source vs. victim via topology) | ❌ | ⚠️ | ✅ **core** |

The gap Pulse targets is the middle rows. The commodity below them (collection, storage, dashboards) we **buy/adopt with OpenTelemetry and off-the-shelf stores** rather than rebuild — reinventing a TSDB is not where the engineering value is.

### 1.3 What differentiates Pulse from a dashboard system

A dashboard is **pull**: a human asks a question by choosing a panel. Pulse is **push**: the system forms and ranks hypotheses and hands the human a *starting conclusion with its receipts*. Concretely, the output artifact of Pulse is not a graph — it is an **Incident** object containing: detected onset time, affected services, a ranked list of **root-cause candidates**, each with an **evidence chain**, a **confidence score**, and a **replayable timeline**. The human's job shifts from *investigator* to *reviewer of a hypothesis*.

---

## 2. System Architecture

### 2.1 High-level architecture

```mermaid
flowchart TB
    subgraph Sources["Instrumented Services (any language)"]
        A1["FluxLimit (Java/Redis)"]
        A2["FlowSight (Java/Postgres/OCR)"]
        A3["ClearClause (Python/Celery/Qdrant)"]
        A4["FileLens (Rust, optional)"]
        A5["...any future service"]
    end

    subgraph Edge["Collection Edge"]
        OTC["OpenTelemetry Collector\n(agent + gateway)"]
    end

    subgraph Ingest["Ingestion Tier (stateless, HPA-scaled)"]
        GW["Telemetry Gateway\n(WebFlux, auth, validate,\nnormalize, dedup key)"]
    end

    subgraph Bus["Event Backbone"]
        K[("Apache Kafka")]
    end

    subgraph Process["Stream Processing Tier"]
        SP["Consumers / Kafka Streams\n(rollups, detectors,\ntrace assembly)"]
    end

    subgraph Storage["Storage"]
        CH[("ClickHouse\nmetrics/traces/logs/events")]
        PG[("PostgreSQL\ncontrol plane:\nservices, incidents,\nevidence, analysis")]
        RD[("Redis\nhot windows, dedup,\ndetector state")]
    end

    subgraph Intel["Intelligence Tier (modular monolith)"]
        DET["Detection module"]
        DEP["Dependency-graph module"]
        COR["Correlation module"]
        RCA["RCA / ranking module"]
        TL["Timeline module"]
    end

    subgraph Serve["Serving"]
        API["Query API / BFF\n(REST + WebSocket)"]
        UI["Dashboard (React)"]
    end

    Sources --> OTC --> GW --> K
    K --> SP
    SP --> CH
    SP --> RD
    SP -- "signal events" --> DET
    DET -- "incident opened" --> COR
    COR --> RCA
    COR --> DEP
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

### 2.2 Service boundaries (the deployables)

We ship **four** deployable units, not one per box in the diagram. This is a conscious rejection of premature microservices.

| Deployable | Responsibility | State | Scaling axis |
|---|---|---|---|
| **telemetry-gateway** | Terminate OTLP, authenticate tenant, validate schema, normalize, assign idempotency keys, produce to Kafka | Stateless | Ingest throughput (RPS/bytes) — HPA on CPU + Kafka producer lag |
| **stream-processor** | Kafka consumers: write to ClickHouse in batches, maintain rollups, feed detector windows in Redis, assemble spans into traces | Stateful in Kafka offsets only | Kafka partition count / consumer group size |
| **intelligence** | Detection, dependency graph, correlation, RCA, timeline — as internal modules behind interfaces | Reads stores; writes control plane | Incident concurrency (low volume, vertical-first) |
| **api-bff** | Query fan-out to ClickHouse/Postgres, WebSocket push for live incidents, auth | Stateless | Query concurrency |

**Why the intelligence tier is a monolith:** correlation, RCA, and dependency scoring are *chatty* with each other and share a rich in-memory model of "the current state of the world" (the dependency graph, recent change events, per-service baselines). Splitting them into network-separated services on day one would trade a method call for an RPC and a distributed transaction for no scaling benefit — incident *volume* is low (tens/day even at scale), it is *analysis depth* that is expensive, and that scales vertically. **Documented split-point:** when the dependency-graph model no longer fits one process's memory, or when RCA needs a GPU/ML runtime the rest doesn't, extract `dependency-graph` and `rca` as separate services behind the same interfaces they already implement.

### 2.3 Data flow (two paths)

**Ingest path (async, high volume):**
`service → OTel Collector → gateway → Kafka → stream-processor → {ClickHouse, Redis}`. Fire-and-forget from the source's perspective; durability is Kafka's job.

**Analysis path (async, low volume, event-triggered):**
`detector fires → "incident.opened" event → correlation reads blast window from ClickHouse/Redis → candidate generation → RCA scoring → persist Incident+Evidence to Postgres → push to UI via WebSocket`.

**Query path (sync, interactive):**
`UI → api-bff → {ClickHouse for telemetry, Postgres for incidents}`. Must be low-latency; this is the only synchronous critical path a human waits on.

### 2.4 Communication patterns & sync/async decisions

| Interaction | Pattern | Why |
|---|---|---|
| Source → Pulse | Async (OTLP over gRPC → Kafka) | Sources must never block on Pulse; backpressure absorbed by Kafka |
| Gateway → processing | Async (Kafka) | Decouples ingest spikes from write throughput; replay on failure |
| Detection → correlation | Async (event) | RCA is expensive and bursty; must not block detection loop |
| Correlation → stores | Sync reads, sync writes to Postgres | Analysis is transactional and needs read-your-writes on the Incident |
| UI → API | Sync REST + async WebSocket | REST for CRUD/query, WebSocket to *push* live incident updates |

The governing rule: **everything on the ingest and analysis paths is asynchronous and replayable; only the human-facing query path is synchronous.**

---

## 3. Design Principles

These are the constraints every component design in this doc is checked against.

1. **Event-driven, log-centric core.** Kafka is the source of truth in-flight. Every derived store (ClickHouse, Redis, Postgres) is a *materialized view* that can be rebuilt by replaying topics. This makes recovery a replay, not a restore.
2. **Loose coupling via schemas, not calls.** Components communicate through versioned Kafka messages and stable store schemas. The intelligence tier never calls the gateway; it reads the world through stores.
3. **Horizontal scalability where volume lives, vertical where depth lives.** Ingest and processing scale out on partitions. Analysis (rare, deep) scales up first. Don't pay distributed-systems tax where there's no volume.
4. **Idempotent processing.** Every telemetry record and every event carries a deterministic idempotency key. Re-delivery (Kafka at-least-once) must be a no-op. ClickHouse `ReplacingMergeTree` + dedup keys; Postgres upserts keyed on natural keys.
5. **Backpressure is designed, not incidental.** The gateway sheds/queues before it falls over. Kafka is the shock absorber. Consumers pull at their own rate. We never let a downstream slow store stall the ingest edge.
6. **Eventual consistency is acceptable everywhere except within an Incident.** Telemetry can lag seconds. But an Incident and its Evidence must be transactionally consistent (Postgres) — an engineer must never see an incident referencing evidence that isn't there yet.
7. **Fault tolerance / graceful degradation.** Loss of the intelligence tier degrades Pulse to "dumb but working" monitoring: ingest and query still function; you just don't get auto-RCA. No single component's failure blinds the platform.
8. **Observability of the observability system ("meta-observability").** Pulse instruments *itself* with OTel and exports to a **separate** Pulse instance (or plain Prometheus) — never to itself, to avoid the circular blind spot where the thing that's down is also the thing that would tell you it's down.
9. **Zero-trust, multi-tenant from day one.** Every telemetry packet is authenticated to a tenant; every query is authorized and tenant-scoped. There is no "internal, therefore trusted" network assumption.
10. **Explainability is a first-class output, not a nice-to-have.** Any automated conclusion (incident, root cause, confidence) must ship with the evidence that produced it. A black-box "it's the database" is worse than useless — it's untrustable.

---

## 4. Technology Selection

Format: **choice → alternatives considered → tradeoff accepted.**

### Backend

- **Java 21 + Spring Boot 3 + Spring WebFlux (gateway & api-bff).**
  *Alternatives:* Go (great for this, lower memory), Rust (best perf, slowest to build).
  *Why:* the ingest edge is I/O-bound fan-in — WebFlux's reactive backpressure (Reactor) maps directly onto "absorb bursts, push to Kafka at Kafka's pace." Java 21 virtual threads also make the *blocking* parts (api-bff query fan-out) cheap without rewriting to reactive.
  *Tradeoff accepted:* higher baseline memory than Go; reactive code is harder to debug. Justified because the team's other services (FluxLimit, FlowSight) are Spring — operational and skills leverage.

- **Intelligence tier: Spring Boot but MVC + virtual threads, not WebFlux.**
  *Why:* RCA logic is CPU-bound graph/stats work with sync reads. Reactive adds complexity with no benefit here. Virtual threads (Java 21) handle the modest concurrency.

- **Kafka (event backbone).**
  *Alternatives:* Redpanda (Kafka-API, simpler ops), Pulsar (tiered storage, geo), NATS JetStream (lighter).
  *Why:* partitioned, replayable, ordered-per-key log is exactly the ingest+replay model. Ecosystem (Kafka Streams, Connect, schema registry) is unmatched.
  *Tradeoff:* operationally heavy (ZK/KRaft, rebalancing). Acceptable; it's the backbone, worth the weight. *Redpanda is the fallback if ops cost bites.*

- **Redis (hot state).**
  *Why:* detector sliding windows, dedup sets, dependency-graph cache, rate/threshold counters — all sub-ms hot reads. This reuses FluxLimit's existing Redis muscle.
  *Tradeoff:* not durable; fine, because everything in it is derivable from Kafka.

### Telemetry

- **OpenTelemetry (instrumentation + collector) — non-negotiable.**
  *Alternatives:* vendor agents (lock-in), Micrometer-only (metrics only, no traces).
  *Why:* one vendor-neutral wire format (OTLP) for metrics, logs, and traces with **context propagation** (trace/span IDs across services) built in. This is what makes cross-signal correlation *possible* — the trace ID is the join key between a slow metric and the log line and the span that caused it.
  *Note:* we **consume** OTLP; we do not run Prometheus/Loki/Tempo as our stores (see below). We keep Prometheus-compatible *scrape* as an ingestion option for legacy exporters.

- **Prometheus / Loki / Tempo:** *considered as stores, rejected as primary.* They're excellent single-signal stores but keeping three separate query engines fragments correlation. We ingest their signal *types* but land everything in **one** analytical store (ClickHouse) so correlation is a single query domain. Prometheus remote-write is accepted as an *input adapter*.

### Storage

- **ClickHouse — primary telemetry store (metrics, traces, logs, events).**
  *Alternatives:* TimescaleDB (Postgres-native, easier, but weaker at high-cardinality analytical scans), Elasticsearch (great logs, expensive, poor for metrics), Prometheus TSDB (metrics only).
  *Why:* columnar, absurdly fast on time-window analytical scans over high-cardinality data, cheap compression, and it can hold *all three* signal types in wide tables so correlation is `JOIN`/`WHERE` in one engine. This is the same reason Uber/Cloudflare/Sentry use it.
  *Tradeoff:* not a transactional store; eventual-consistency, no real updates (we use `ReplacingMergeTree`). Fine for append-only telemetry.

- **PostgreSQL — control plane (services, deployments, incidents, evidence, analysis results).**
  *Why:* this data is relational, transactional, low-volume, and must be strongly consistent (see principle 6). Postgres is the boring correct choice.

- **TimescaleDB:** *rejected as primary* (ClickHouse wins on our access pattern) but noted as the lower-ops alternative if ClickHouse operational cost is prohibitive for an early deployment.

- **Neo4j — deferred, not adopted.**
  *Why deferred:* the service dependency graph is small (10²–10³ nodes, 10³–10⁴ edges). That fits in memory and is queryable via Postgres recursive CTEs. A dedicated graph DB is operational weight for a graph a laptop holds. *Adopt Neo4j only when* the graph grows past what an in-process model serves comfortably, or when we need rich multi-hop graph *algorithms* (centrality, community detection) at scale. Documented as a clean swap behind the `DependencyGraph` interface.

### Frontend

- **React + TypeScript + Tailwind** — standard, fast to build, team already uses it (FlowSight, ClearClause, FileLens front-ends).
- **React Flow** — the dependency graph and evidence graph are node-edge canvases; React Flow is purpose-built for interactive graph UIs.
- **D3.js** — the timeline/replay view needs custom synchronized time-series brushing that off-the-shelf chart libs don't do well; D3 for the bespoke bits only (not for every chart — use a lighter lib like `visx`/`recharts` for standard panels to keep velocity).

### Infrastructure

- **Docker Compose (local), Kubernetes (prod), Terraform (provisioning).**
  *Why:* Compose gives a one-command local stack (Kafka + ClickHouse + Postgres + Redis + services). K8s gives HPA for the stateless tiers and StatefulSets for the stores. Terraform makes the cloud substrate reproducible. Standard, defensible, hireable-for.

---

## 5. Repository Architecture

A **monorepo** — the services share protobuf/Avro schemas, a common telemetry-model library, and CI. Polyrepo would duplicate the schema contracts and desynchronize them.

```
pulse/
├── libs/
│   ├── telemetry-model/        # shared: normalized signal types, idempotency keys
│   ├── schema/                 # Avro/protobuf topic schemas + registry client
│   └── common-security/        # tenant auth, JWT/mTLS helpers
├── services/
│   ├── telemetry-gateway/      # WebFlux; OTLP intake → validate/normalize → Kafka
│   ├── stream-processor/       # Kafka consumers → ClickHouse batch writes, rollups,
│   │                           #   trace assembly, detector window maintenance (Redis)
│   ├── intelligence/           # modular monolith:
│   │   ├── detection/          #   rules + statistical anomaly detectors
│   │   ├── dependency/         #   graph build/update + health scoring
│   │   ├── correlation/        #   candidate generation + evidence collection
│   │   ├── rca/                #   scoring, ranking, confidence, explanation
│   │   └── timeline/           #   event ordering + timeline/replay assembly
│   └── api-bff/                # REST + WebSocket; query fan-out; auth
├── frontend/
│   └── dashboard/              # React/TS/Tailwind; React Flow + D3 views
├── infrastructure/
│   ├── docker/                 # Dockerfiles + docker-compose.yml (local stack)
│   ├── kubernetes/             # Helm charts / manifests: Deployments, StatefulSets, HPA, Ingress
│   └── terraform/              # cloud substrate: managed K8s, object store, DNS, secrets
├── contracts/                  # OpenAPI specs + consumer-driven contract tests (Pact)
└── docs/                       # this doc, ADRs, runbooks
```

**Module responsibilities (the interesting ones):**
- `telemetry-model` is the spine: every service depends on it for the normalized `Signal` type, so a schema change is one PR, one compile, one blast radius.
- `intelligence/*` are Java packages (or Gradle sub-modules) with **interfaces at their boundaries** (`DependencyGraph`, `CorrelationEngine`, `RootCauseRanker`). They're wired in-process today; each interface is a future service boundary.
- `contracts/` holds consumer-driven contract tests so the frontend and api-bff can't drift silently.

---

## 6. Telemetry Collection Architecture

Pulse does **not** invent instrumentation. Services emit **OpenTelemetry** signals; Pulse is an OTLP endpoint. This keeps the integration burden on the source to "add the OTel SDK + point it at Pulse."

### 6.1 Metrics

Emitted as OTLP metrics (or Prometheus remote-write for legacy). Standard set every service should expose:

| Metric | Type | Why it matters for RCA |
|---|---|---|
| `http.server.duration` (p50/p95/p99) | histogram | primary symptom signal (latency) |
| `http.server.request.count{status}` | counter | error-rate signal (5xx, 429) |
| `db.client.duration`, `db.pool.active/idle/pending` | histogram/gauge | pool exhaustion — a top RCA cause |
| `process.cpu`, `process.memory`, `jvm.gc.*` | gauge | resource saturation candidates |
| `queue.depth`, `queue.lag` | gauge | async backlog (Celery, Kafka consumer lag) |

Convention: services attach **resource attributes** (`service.name`, `service.version`, `deployment.environment`, `tenant.id`). `service.version` is what lets correlation tie a symptom to a specific deploy.

### 6.2 Logs

OTLP logs (or stdout → collector). Pulse cares about **structured** logs with the **trace context injected** (`trace_id`, `span_id` fields). The single most valuable thing a service can do for Pulse is emit `trace_id` on its error logs — it turns "a scary stack trace somewhere" into "the exact span in the exact trace of the failing request."

### 6.3 Distributed traces

The join key across everything. A request:

```mermaid
sequenceDiagram
    participant C as Client
    participant API as API Gateway
    participant S as Service
    participant DB as PostgreSQL
    participant R as Redis
    C->>API: request [trace_id=T, span=A]
    API->>S: [trace_id=T, span=B, parent=A]
    S->>DB: query [trace_id=T, span=C, parent=B]
    S->>R: get [trace_id=T, span=D, parent=B]
    DB-->>S: rows
    R-->>S: value
    S-->>API: response
    API-->>C: response
```

- **trace_id** — one per end-to-end request, propagated via W3C `traceparent` header. Constant across all hops.
- **span_id** — one per operation; `parent_span_id` builds the tree.
- **context propagation** — OTel SDK injects/extracts `traceparent` on every outbound/inbound call (HTTP headers, Kafka record headers, gRPC metadata). This is automatic for instrumented clients; the only manual work is on custom transports.

**Why traces are the backbone of correlation:** the trace tree *is* a real-time sample of the dependency graph, and a span's duration/error tells you *which hop* in a slow request was slow. Section 8 and 11 both consume this.

---

## 7. Telemetry Ingestion Pipeline

```mermaid
flowchart LR
    APP["Service + OTel SDK"] -->|OTLP/gRPC| OTC["OTel Collector\n(batch, retry,\nresource detect)"]
    OTC -->|OTLP| GW["Telemetry Gateway"]
    GW -->|Avro| K[("Kafka")]
    K --> SP["stream-processor"]
    SP --> CH[("ClickHouse")]
    SP --> RD[("Redis windows")]
```

### 7.1 Topics & partitioning

Separate topics per signal type (different schemas, retention, throughput):

| Topic | Key | Partitions (initial) | Retention |
|---|---|---|---|
| `pulse.metrics` | `tenant:service:metric` | 24 | 7d (raw); rollups longer in CH |
| `pulse.logs` | `tenant:service` | 24 | 3d |
| `pulse.traces` | `trace_id` | 24 | 3d |
| `pulse.events` | `tenant:service` | 6 | 30d (deploys/config — precious, low volume) |
| `pulse.incidents` | `incident_id` | 6 | 90d |
| `pulse.dlq.*` | original key | 3 | 14d |

**Partitioning strategy rationale:**
- Trace spans keyed by **`trace_id`** so *all spans of one trace land on one partition, in order* — the stream-processor can assemble a trace without cross-partition shuffles.
- Metrics keyed by `tenant:service:metric` so a given series is ordered and detector windows are consistent.
- **Never key by something unbounded-cardinality** (e.g. raw `span_id`) — you'd get hot/empty partition skew.

### 7.2 Serialization & schema evolution

- **Avro + Schema Registry.** Compact, schema'd, and the registry enforces **backward-compatible** evolution (add optional fields, never remove/rename required ones). JSON was rejected: too big at this volume, no enforced contract. Protobuf is a fine alternative; Avro chosen for first-class registry compatibility checks.
- **Evolution rule:** additive-only. New consumers read old data (defaults for new fields); old consumers ignore new fields. A breaking change means a new topic version (`pulse.metrics.v2`) and a dual-write migration window — never an in-place break.

**Example normalized record (Avro logical view):**
```json
{
  "tenant_id": "acme",
  "service_name": "checkout",
  "service_version": "1.42.0",
  "signal_type": "metric",
  "name": "http.server.duration",
  "timestamp_unix_nano": 1737045600000000000,
  "value": 512.0,
  "attributes": { "http.route": "/pay", "status": "500" },
  "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
  "idempotency_key": "acme:checkout:http.server.duration:1737045600:/pay:500"
}
```
The `idempotency_key` is deterministic → re-delivery dedups cleanly (principle 4).

---

## 8. Correlation Engine Design

This is the component that earns Pulse the word "intelligent." Everything else is plumbing to feed it. Its job: **given a detected symptom, find what caused it, with evidence.**

### 8.1 The core idea

A failure has an **onset time** `t₀` and one or more **affected services**. *Something changed* around `t₀`. The correlation engine generates **candidate causes** from everything that changed in a window around `t₀`, then scores each candidate on how well it explains the symptom.

Four dimensions make a candidate a good explanation:

1. **Temporal proximity** — did it happen just *before* the symptom onset? (cause precedes effect)
2. **Topological proximity** — is it on/near the failing service in the dependency graph? (faults propagate along edges)
3. **Signal strength** — how anomalous is the candidate itself (z-score magnitude)?
4. **Directionality** — is the candidate *upstream* of the symptom (a plausible source) rather than *downstream* (a victim)?

### 8.2 Algorithm (candidate generation → scoring)

```
INPUT: symptom = {service S, signal, onset t₀, severity}
WINDOW: W = [t₀ - lookback, t₀ + settle]   # lookback ~ 10–15 min, settle ~ 2 min

candidates = []

# 1. Change events (highest prior — deploys/config are the #1 real-world cause)
for e in change_events(services near S in dep-graph, within W):
    candidates.add(Candidate(kind=CHANGE, ref=e, Δt=t₀-e.time))

# 2. Anomalous metrics on S and its dependencies
for svc in dependency_closure(S, depth=2):
    for m in metrics(svc, W):
        z = robust_zscore(m, baseline(svc, m))
        if |z| > τ:
            candidates.add(Candidate(kind=METRIC, ref=(svc,m), z=z, Δt=onset(m)-t₀))

# 3. Trace-level failures (which hop broke?)
for span in error_or_slow_spans(traces touching S, W):
    candidates.add(Candidate(kind=TRACE, ref=span, ...))

# 4. Infra events (node pressure, evictions, restarts)
for i in infra_events(hosts of S's pods, W):
    candidates.add(Candidate(kind=INFRA, ref=i, Δt=...))

# SCORE each candidate
for c in candidates:
    c.score = w_t * temporal(c.Δt)
            + w_g * topological(distance(c.service, S))
            + w_s * strength(c.z or c.severity)
            + w_d * directionality(c.service, S)   # +upstream, -downstream
    c.evidence = collect_evidence(c)               # the receipts

return rank_desc(candidates)
```

### 8.3 Scoring model (concrete)

Each candidate gets a score in [0, 1]:

```
score(c) = w_t·T(Δt) + w_g·G(d) + w_s·S(z) + w_d·D(dir)

T(Δt)  temporal: 1.0 if change is 0–5 min BEFORE onset, decaying to 0
       by 15 min before; ~0 and penalized if AFTER onset (effects don't cause causes)
G(d)   topological: 1/(1+d) where d = hops from candidate service to symptom service
S(z)   strength: min(1, |z|/z_ref)  (z_ref ≈ 6)
D(dir) directionality: +1 upstream, 0 same node, −1 downstream (a downstream
       anomaly is usually a VICTIM, not the cause)

initial weights: w_t=0.35, w_g=0.25, w_s=0.20, w_d=0.20   (tunable; see §10.4)
```

The weights are a **starting heuristic**, not learned. They're config, versioned, and adjustable per tenant. §10 explains why we resist calling the resulting number a "probability."

### 8.4 Data structures

- **Dependency graph** (from §11) held in memory as an adjacency list, plus a reverse index for upstream/downstream lookups.
- **Change-event log** — an interval/time-indexed structure (sorted by time, indexed by service) for O(log n) "what changed near t₀ for these services" queries. Backed by the `pulse.events` topic and the `deployments`/`events` tables.
- **Baseline store** — per `(service, metric)` rolling statistics (median + MAD) in Redis, updated by the stream-processor, for O(1) z-score computation.
- **Evidence graph** — a small DAG per incident linking `symptom → candidate → supporting signals`, persisted to Postgres and rendered in the UI (§17).

### 8.5 Correlation windows

- **Lookback (10–15 min):** long enough to catch a deploy that degraded things slowly, short enough to avoid dragging in unrelated changes. Adaptive: widen if no strong candidate found, cap at 30 min.
- **Settle (~2 min):** include a little *after* onset to capture the fault fully manifesting, but weight post-onset changes negatively for causality.
- Windows are anchored on **detected onset**, not alert time — often minutes apart (see §12).

### 8.6 Worked example (the latency spike)

> Symptom: `checkout` p99 latency 400 ms → 3 s at `t₀ = 10:02`.

Correlation runs:
- **Change events (near checkout, W):** `payment-service v2.3.1 deployed at 10:00` → `Δt = -2 min`, upstream of checkout. `T=1.0, G=0.5 (1 hop), D=+1`. Strong.
- **Metrics:** `payment-service.db.pool.pending` z=+7 starting 10:01. `S≈1.0`. `checkout.cpu` z=+0.3 (normal — *excludes* CPU). `db.client.duration` on payment z=+5.
- **Traces:** error spans concentrated on `payment → db` hop, not on `checkout` itself → checkout is a **victim**, payment is the **source**.

Top candidate: *payment-service v2.3.1 deploy → DB connection pool exhaustion*, with the deploy event, the pool-pending metric, the DB-latency metric, and the trace hop as evidence. CPU explicitly noted as normal (negative evidence rules out a whole class of causes — this is as valuable as positive evidence). This is exactly the RCA in the brief; §10 turns it into a ranked output.
---

## 9. Incident Detection Engine

Detection answers *"is this an incident?"* — the trigger for everything in §8/§10. **Deliberately not ML on day one** (per brief). Two layers: rules and robust statistics.

### 9.1 Rule-based detection

Human-authored, high-precision rules for known-bad states. Evaluated continuously against Redis windows:

```
RULE "error-rate + latency" (severity: high):
  WHEN  rate(http_5xx / http_total, 5m) > 0.05
  AND   p99(http.server.duration, 5m) > 2 * baseline_p99
  FOR   2m                        # sustained, not a blip
  THEN  open_incident(service, signals=[error_rate, latency])

RULE "saturation" (severity: high):
  WHEN  db.pool.pending > 0 FOR 1m
  OR    queue.lag growing AND queue.consumer_rate ≈ 0
  THEN  open_incident(...)
```

Rules are **config (YAML), versioned, hot-reloadable** — not code. `FOR` clauses (sustain windows) kill single-spike noise.

### 9.2 Statistical detection

For the unknown-unknowns rules can't enumerate. Per `(service, metric)`:

- **Baseline:** rolling **median + MAD** (median absolute deviation), *not* mean + stddev. MAD is robust — a few outlier points (which is exactly what an incident is) don't poison the baseline the way stddev does.
- **Robust z-score:** `z = 0.6745·(x − median) / MAD`. Flag when `|z| > τ` (τ≈4) sustained.
- **EWMA** for trend: an exponentially-weighted moving average catches gradual drift a fixed threshold misses (slow memory leak → gradual latency creep).
- **Seasonality guard:** compare against same-time-yesterday / same-time-last-week baselines so the daily traffic peak isn't flagged as an anomaly. (Simple: keep hourly baselines. This alone removes most false positives.)

### 9.3 Detection → incident lifecycle

```mermaid
stateDiagram-v2
    [*] --> Watching
    Watching --> Suspected: rule/stat threshold crossed
    Suspected --> Watching: recovered before sustain window
    Suspected --> Open: sustained past FOR clause
    Open --> Correlating: emit incident.opened
    Correlating --> Analyzed: RCA attached
    Analyzed --> Resolved: signals return to baseline (auto) or human closes
    Resolved --> [*]
```

**De-duplication / flap control:** a service already `Open` doesn't spawn a second incident for a related signal — new signals *attach* to the open incident. Correlated incidents across services within a window are grouped into one **incident** with multiple affected services (avoids alert storms where one root cause pages ten teams).

*ML deferral note:* once we have a corpus of labelled resolved incidents (§10.4), statistical detection can be augmented with a learned anomaly model (e.g. per-metric forecasting with residual scoring). Not before we have labels — an unsupervised model with no feedback loop just moves the false-positive problem around.

---

## 10. Root Cause Analysis Engine

RCA consumes the ranked candidates from §8 and produces the **human-facing conclusion**: a ranked hypothesis with evidence and a confidence number.

### 10.1 Input / output

**Input:** an `Open` incident (service, onset, signals) + the scored candidate list.

**Output (the Incident's `analysis` object):**
```json
{
  "incident_id": "inc_8842",
  "onset": "2025-01-16T10:02:00Z",
  "affected_services": ["checkout", "payment-service"],
  "root_cause_candidates": [
    {
      "rank": 1,
      "hypothesis": "payment-service DB connection pool exhaustion following deploy v2.3.1",
      "confidence": 0.92,
      "evidence": [
        {"type": "change",  "detail": "payment-service v2.3.1 deployed", "at": "10:00", "weight": 0.35},
        {"type": "metric",  "detail": "db.pool.pending z=+7 from 10:01", "weight": 0.28},
        {"type": "metric",  "detail": "db.client.duration z=+5",         "weight": 0.17},
        {"type": "trace",   "detail": "errors localized to payment→db hop","weight": 0.12},
        {"type": "negative","detail": "checkout CPU normal (z=0.3) — not resource-bound", "weight": 0.0}
      ]
    },
    { "rank": 2, "hypothesis": "downstream DB instance degradation", "confidence": 0.31, "evidence": [...] }
  ]
}
```

### 10.2 Scoring & ranking

RCA aggregates a candidate's supporting evidence into a single score, then normalizes across candidates:

```
raw(c)        = Σ evidence_weight · evidence_strength        # from §8.3 dimensions
confidence(c) = raw(c) / Σ_over_all_candidates raw          # relative share
               · separation_factor                          # gap to #2 candidate
```

The **separation factor** matters: if candidate #1 scores 0.9 and #2 scores 0.1, we're confident. If #1 is 0.4 and #2 is 0.38, we are *not* confident even though #1 "won" — and the UI must say so ("two competing hypotheses"). A ranking engine that always emits high confidence is lying.

### 10.3 The evidence graph & explainability

Every conclusion is backed by an **evidence DAG**: `symptom ← candidate ← [supporting signals]`. It's persisted and rendered so the engineer sees *why*. **Negative evidence is first-class** — "CPU was normal, so this is not a resource problem" eliminates hypotheses and is shown explicitly. This is the anti-black-box guarantee: no conclusion without a chain a human can inspect and overrule.

### 10.4 On "confidence: 92%" — intellectual honesty

That 92% is a **heuristic score, not a calibrated probability.** We do not have ground truth that this method is right 92% of the time. Presenting a made-up percentage as if it were statistically validated would be dishonest and, worse, would erode trust the first time a confident-looking RCA is wrong. So:

- The UI frames it as **"Confidence: High (0.92)"** with the evidence, not "92% probability this is the cause."
- We build calibration *toward* real probability by capturing **engineer feedback** ("was this right?" thumbs up/down + actual cause) on every resolved incident. That labelled corpus is what (a) tunes the §8.3 weights via simple logistic regression and (b) unlocks the V3 ML path. Until calibrated, we're honest that it's a ranked heuristic — which is still enormously useful.

---

## 11. Dependency Graph Engine

### 11.1 Automatic discovery from traces

The dependency graph is **inferred, not configured.** Every trace is a live sample of "who calls whom." The stream-processor extracts, per trace, the set of `(caller_service → callee_service)` edges from parent/child spans and emits edge observations. The dependency engine aggregates these into a weighted graph.

```mermaid
flowchart LR
    CO["checkout"] --> PY["payment-service"]
    CO --> INV["inventory"]
    PY --> DB[("postgres")]
    PY --> RD[("redis")]
    INV --> DB
```

### 11.2 Graph model

- **Nodes:** services (+ resource nodes: DBs, caches, queues, inferred from `db.system`/`peer.service` span attributes).
- **Edges:** directed `caller → callee`, weighted by call volume, decorated with rolling latency/error stats per edge.
- **Freshness:** edges have a last-seen timestamp; unseen for N hours → decayed/removed. The graph *breathes* with the live system.

### 11.3 Storage choice

In-memory adjacency list (source of truth for reads during correlation), **snapshotted to Postgres** (`service_edges` table) for durability and history. **Not Neo4j** — see §4. Rebuildable by replaying `pulse.traces`. When multi-hop graph *algorithms* at scale are needed, the `DependencyGraph` interface swaps to a graph DB with no caller changes.

### 11.4 Dependency health scoring

Each node/edge carries a rolling health score (error rate + latency vs. baseline). This does two jobs: (1) colors the UI graph, and (2) feeds correlation's **directionality** term — an unhealthy *upstream* node near the symptom is a prime suspect; an unhealthy *downstream* node is likely a victim. The graph is thus not decoration; it's an input to RCA.

---

## 12. Incident Timeline Reconstruction

### 12.1 Why detected-onset ≠ alert-time

The single most common failure of naive tooling: it shows the timeline starting when it *alerted*, not when the system *turned*. Pulse reconstructs the true sequence:

```
10:00:00  ▸ CHANGE   payment-service v2.3.1 deployed
10:01:10  ▸ SIGNAL   db.pool.pending began rising (z crosses +4)
10:02:00  ▸ ONSET    checkout p99 latency turned (change-point)
10:03:30  ▸ SIGNAL   http 5xx rate crossed 5%
10:04:00  ▸ DETECT   incident opened (sustain window satisfied)
10:04:02  ▸ ANALYZE  RCA attached (confidence 0.92)
```

Note detection fired at 10:04 but **onset was 10:02** and the **cause was at 10:00**. The timeline surfaces all three.

### 12.2 Event sourcing principles

Every fact about an incident is an **immutable, timestamped event** appended to an incident event log (`incident_events` in Postgres, mirrored to the `pulse.incidents` topic). The Incident's current state is a *fold* over its events. This gives: perfect auditability, trivial replay (§13), and no destructive updates.

### 12.3 Ordering & timestamps — the hard part

Cross-service timestamps are **not trustworthy** (clock skew). Mitigations:
- Trust **relative ordering within a trace** (single logical clock via span parent/child) absolutely.
- For cross-service ordering, use **event timestamps but tolerate skew** — bucket to a resolution (e.g. 1s) and, where a trace links two events, prefer the trace's causal order over raw wall-clock.
- **Change-point detection** (not thresholds) locates true onset: run a CUSUM/Bayesian change-point pass on the symptom metric to find where the distribution shifted, which is usually *earlier* than any threshold crossing.
- Store all times as UTC unix-nanos; render in the viewer's tz.

### 12.4 Storage

`incident_events(incident_id, seq, event_type, service, payload, ts_unix_nano)` — append-only, indexed on `(incident_id, ts)`. Telemetry backing the timeline stays in ClickHouse; the timeline stores *references + summary*, not copies, and hydrates detail from ClickHouse on demand (keeps Postgres small).

---

## 13. Failure Replay System

Let engineers scrub an incident like a video: watch CPU, memory, latency, errors, and events move together through the failure.

### 13.1 Backend

- Replay is a **time-bounded, multi-signal query** against ClickHouse for `[t₀-lookback, resolved+cooldown]` across the affected services, plus the `incident_events` log for annotations.
- Served pre-aggregated at a step (e.g. 5s buckets) so the frontend gets a compact, aligned frame series — not millions of raw points. ClickHouse's time-bucket aggregation does this in one query.
- Exposed as `GET /api/incidents/{id}/replay?from&to&step` returning aligned frames:
```json
{ "step_s": 5, "series": ["cpu","mem","p99","err_rate"],
  "frames": [ {"t":"10:00:00","cpu":0.3,"mem":0.5,"p99":410,"err_rate":0.001}, ... ],
  "markers": [ {"t":"10:00:00","label":"deploy v2.3.1"}, {"t":"10:02:00","label":"onset"} ] }
```

### 13.2 Frontend visualization

- A **synchronized multi-lane time-series** (D3): one lane per signal, a shared time cursor, event markers as vertical lines across all lanes. A **scrubber** moves the cursor; a **play** button animates it.
- The value: you *see* the pool-pending line rise, *then* latency turn, *then* errors — the causal cascade is visible, not inferred from prose. Event markers (deploy, onset, detect) anchor it to the timeline (§12).

---

## 14. Integration With Existing Projects

These are **example telemetry sources**, not special cases. Each integrates by adding the OTel SDK and emitting the standard signals from §6. Pulse treats them identically to any future service — the integration *pattern* is the deliverable, the three apps just prove it.

### 14.1 FluxLimit (Java 21 / Spring / Redis / Micrometer)

- **Micrometer → OTLP:** FluxLimit already uses Micrometer; add the Micrometer OTLP registry (or the Micrometer→OTel bridge) and point at the gateway. Zero new instrumentation library.
- **Rate-limit domain metrics:** `ratelimit.allowed`, `ratelimit.rejected{reason=429}`, `ratelimit.tokens.remaining`, `ratelimit.window.util`. Emit rate-limit *decisions* as events on `pulse.events` too (they're state changes worth correlating).
- **Redis telemetry:** `redis.command.duration`, `redis.connections.active`, pool pending. FluxLimit's token-bucket/sliding-window state lives in Redis — Redis latency is directly on its critical path.
- **Overload detection:** a rule — `rate(429) rising AND redis.command.duration z>4` → open incident.

> **Example incident (Redis latency → 429 spike):** Redis p99 climbs (z=+6). FluxLimit's token refresh slows → buckets don't replenish → `ratelimit.rejected{429}` spikes. Correlation ranks **Redis latency (upstream dependency, temporally leading, high z)** as root cause; the 429 spike is the *victim* symptom. Directionality term nails source vs. victim.

### 14.2 FlowSight (Java / Spring / Postgres / React / OCR / async)

- **OCR pipeline tracing:** wrap the OCR pipeline stages in spans (`ocr.enqueue → ocr.process → analytics.compute`) so a slow receipt shows *which stage* is slow. `trace_id` propagates through the async handoff via Kafka/queue record headers.
- **Async monitoring:** `queue.depth`, `queue.lag`, worker `process.duration`, worker health. A stalled worker shows as depth-growing + consumer-rate-≈0.
- **DB bottleneck detection:** `db.pool.*`, `db.client.duration`, slow-query events.

> **Example incident (receipt latency ↑ because OCR worker failing):** OCR worker crash-loops → `queue.depth` grows, `ocr.process` error spans rise, end-to-end receipt latency climbs. Correlation localizes to the OCR stage span (not the DB, not the API) and links the worker restart infra events as evidence. Timeline shows worker crash *before* the queue backup.

### 14.3 ClearClause (Python / FastAPI / Celery / Postgres / Qdrant / RAG)

- **Celery monitoring:** task `duration`, `retries`, `failures`, and **queue lag per queue** — the classic Celery backlog signal. Use the OTel Celery + FastAPI auto-instrumentation.
- **Embedding & Qdrant latency:** `embedding.duration`, `qdrant.search.duration`, `qdrant.upsert.duration`. RAG latency is usually *either* the embedding model *or* the vector store — instrument both so correlation can tell them apart.
- **RAG pipeline observability:** trace the full chain `retrieve → embed → vector-search → LLM-call → compose`, each a span. A slow answer resolves to a specific hop.

> **Example incident (document processing queue backlog):** Qdrant search latency rises (z=+5) → Celery RAG tasks take longer → task rate can't keep up with ingest → `celery.queue.lag` grows unbounded. Correlation ranks **Qdrant latency** as source; the queue backlog is the downstream symptom. Negative evidence: CPU/mem on Celery workers normal → it's not worker starvation, it's the dependency.

### 14.4 FileLens (Rust / Tauri — optional)

A **desktop** app is a different shape: no server to scrape, possibly offline. Pattern: the app buffers OTel signals locally (SQLite) and **batch-ships** on connectivity to the gateway. Demonstrates Pulse's generality — the ingest contract (OTLP → gateway) doesn't care that the source is a laptop.

---

## 15. Database Design

Two stores, two jobs. **Postgres = control plane (below). ClickHouse = telemetry (append-only, §4).**

### 15.1 PostgreSQL control-plane schema

```sql
-- Tenancy underpins everything (multi-tenant, §19)
CREATE TABLE tenants (
    id            UUID PRIMARY KEY,
    name          TEXT NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE services (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenants(id),
    name          TEXT NOT NULL,
    environment   TEXT NOT NULL,
    metadata      JSONB DEFAULT '{}',
    UNIQUE (tenant_id, name, environment)
);

-- Change events: the #1 correlation input
CREATE TABLE deployments (
    id            UUID PRIMARY KEY,
    service_id    UUID NOT NULL REFERENCES services(id),
    version       TEXT NOT NULL,
    deployed_at   TIMESTAMPTZ NOT NULL,
    deployed_by   TEXT,
    metadata      JSONB DEFAULT '{}'
);

-- Generic change/infra/app events (config change, scale, restart, feature flag)
CREATE TABLE events (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenants(id),
    service_id    UUID REFERENCES services(id),
    event_type    TEXT NOT NULL,          -- deploy|config|infra|flag|app
    occurred_at   TIMESTAMPTZ NOT NULL,
    payload       JSONB DEFAULT '{}',
    idempotency_key TEXT UNIQUE           -- dedup (§4)
);
CREATE INDEX ON events (tenant_id, service_id, occurred_at);

CREATE TABLE incidents (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenants(id),
    status        TEXT NOT NULL,          -- open|correlating|analyzed|resolved
    severity      TEXT NOT NULL,
    onset_at      TIMESTAMPTZ NOT NULL,   -- detected onset, not alert time (§12)
    detected_at   TIMESTAMPTZ NOT NULL,
    resolved_at   TIMESTAMPTZ,
    title         TEXT
);
CREATE INDEX ON incidents (tenant_id, status, onset_at);

-- Many-to-many: one incident can affect many services
CREATE TABLE incident_services (
    incident_id   UUID REFERENCES incidents(id),
    service_id    UUID REFERENCES services(id),
    role          TEXT,                   -- source|victim
    PRIMARY KEY (incident_id, service_id)
);

-- Event-sourced timeline (§12)
CREATE TABLE incident_events (
    incident_id   UUID REFERENCES incidents(id),
    seq           BIGINT NOT NULL,
    event_type    TEXT NOT NULL,
    service_id    UUID REFERENCES services(id),
    payload       JSONB DEFAULT '{}',
    ts_unix_nano  BIGINT NOT NULL,
    PRIMARY KEY (incident_id, seq)
);

CREATE TABLE analysis_results (
    id            UUID PRIMARY KEY,
    incident_id   UUID NOT NULL REFERENCES incidents(id),
    generated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    engine_version TEXT NOT NULL,          -- which weights/rules produced this
    candidates    JSONB NOT NULL           -- ranked hypotheses (§10.1 shape)
);

CREATE TABLE evidence (
    id            UUID PRIMARY KEY,
    analysis_id   UUID NOT NULL REFERENCES analysis_results(id),
    candidate_rank INT NOT NULL,
    evidence_type TEXT NOT NULL,           -- change|metric|trace|infra|negative
    detail        TEXT NOT NULL,
    weight        NUMERIC(4,3),
    ref           JSONB                    -- pointer to ClickHouse rows / event id
);

-- Dependency graph snapshot (§11.3)
CREATE TABLE service_edges (
    tenant_id     UUID NOT NULL REFERENCES tenants(id),
    caller_id     UUID NOT NULL REFERENCES services(id),
    callee_id     UUID NOT NULL REFERENCES services(id),
    call_volume   BIGINT,
    error_rate    NUMERIC,
    p99_ms        NUMERIC,
    last_seen_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, caller_id, callee_id)
);

-- Feedback loop for calibration (§10.4)
CREATE TABLE rca_feedback (
    id            UUID PRIMARY KEY,
    incident_id   UUID NOT NULL REFERENCES incidents(id),
    was_correct   BOOLEAN,
    actual_cause  TEXT,
    submitted_by  TEXT,
    submitted_at  TIMESTAMPTZ DEFAULT now()
);
```

### 15.2 Relationships (ER)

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

### 15.3 ClickHouse (telemetry) — sketch

```sql
CREATE TABLE metrics (
    tenant_id      LowCardinality(String),
    service_name   LowCardinality(String),
    service_version LowCardinality(String),
    name           LowCardinality(String),
    ts             DateTime64(9),
    value          Float64,
    attributes     Map(String, String),
    trace_id       String,
    idempotency_key String
) ENGINE = ReplacingMergeTree           -- dedup on re-delivery (§4)
ORDER BY (tenant_id, service_name, name, ts);
-- analogous `traces` and `logs` tables; rollups via materialized views
```
`ORDER BY (tenant, service, name, ts)` is the whole game — it makes "give me this series in this window" a contiguous range scan. `LowCardinality` + columnar = tiny storage, fast scans.

---

## 16. API Design

REST for query/CRUD, WebSocket for live incident push. All endpoints tenant-scoped (tenant from auth token, never from the URL — §19). Versioned under `/api/v1`.

### 16.1 Endpoints

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/v1/incidents` | list incidents (filter: status, severity, service, time) |
| GET | `/api/v1/incidents/{id}` | incident detail + latest analysis |
| GET | `/api/v1/incidents/{id}/timeline` | event-sourced timeline (§12) |
| GET | `/api/v1/incidents/{id}/replay` | aligned multi-signal frames (§13) |
| POST | `/api/v1/incidents/{id}/feedback` | RCA feedback (§10.4) |
| GET | `/api/v1/services` | discovered services + health |
| GET | `/api/v1/services/{id}/health` | rolling health score + key signals |
| GET | `/api/v1/dependencies` | dependency graph (nodes+edges) for the graph view |
| POST | `/api/v1/events` | ingest a change event (deploy hook, CI, flag flip) |
| WS | `/api/v1/stream/incidents` | live incident open/update push |

### 16.2 Examples

**`GET /api/v1/incidents?status=open&severity=high`**
```json
{
  "data": [
    {
      "id": "inc_8842",
      "title": "checkout latency degradation",
      "status": "analyzed",
      "severity": "high",
      "onset_at": "2025-01-16T10:02:00Z",
      "affected_services": [
        {"name": "checkout", "role": "victim"},
        {"name": "payment-service", "role": "source"}
      ],
      "top_hypothesis": "payment-service DB pool exhaustion (deploy v2.3.1)",
      "confidence": 0.92
    }
  ],
  "page": {"cursor": "eyJvIjoxMH0", "has_more": false}
}
```

**`GET /api/v1/incidents/inc_8842/timeline`**
```json
{
  "incident_id": "inc_8842",
  "events": [
    {"seq":1,"ts":"10:00:00Z","type":"change","service":"payment-service","detail":"deploy v2.3.1"},
    {"seq":2,"ts":"10:01:10Z","type":"signal","service":"payment-service","detail":"db.pool.pending z=+4"},
    {"seq":3,"ts":"10:02:00Z","type":"onset","service":"checkout","detail":"p99 change-point"},
    {"seq":4,"ts":"10:04:00Z","type":"detect","service":"checkout","detail":"incident opened"},
    {"seq":5,"ts":"10:04:02Z","type":"analyze","service":"payment-service","detail":"RCA confidence 0.92"}
  ]
}
```

**`POST /api/v1/events`** (deploy webhook — this is how change-awareness gets fed)
```json
// request
{ "service": "payment-service", "event_type": "deploy",
  "version": "2.3.1", "occurred_at": "2025-01-16T10:00:00Z",
  "idempotency_key": "deploy:payment-service:2.3.1" }
// response 202
{ "id": "evt_5561", "status": "accepted" }
```

**Error envelope (consistent everywhere):**
```json
{ "error": { "code": "INCIDENT_NOT_FOUND", "message": "No incident inc_9999 for tenant acme", "request_id": "req_..." } }
```

---

## 17. Dashboard Design

Five pages, each answering one of the §1.1 questions. Design principle: **lead with the conclusion, make the evidence one click away.** Never open on a wall of raw graphs — that's the tool Pulse is trying to beat.

1. **System Overview** — fleet health at a glance: service health tiles (color = rolling health score), open-incident banner, throughput/error sparklines. *UX:* triage-first — red services and active incidents dominate; healthy fleet is calm/quiet. Answers *"is anything wrong right now?"*

2. **Service Dependency Graph** (React Flow) — the live topology, nodes colored by health, edges by error/latency. Click a node → its signals + incidents. *UX:* this is the mental model of the system; during an incident it shows the *blast radius* and highlights source vs. victim. Answers *"which service caused it?"*

3. **Incident Details** — the hero page. Top: the hypothesis + confidence + affected services (source/victim). Middle: the **evidence graph** (React Flow: symptom ← cause ← signals, negative evidence shown greyed). Bottom: timeline strip. *UX:* the engineer reads the conclusion first, then drills into evidence to trust or reject it. Answers *"what failed / what's the evidence / how confident?"*

4. **Root Cause Analysis** — expanded ranked candidates (#1, #2, #3) with per-candidate evidence and the separation between them ("high confidence" vs. "two competing hypotheses"). Feedback buttons (right/wrong + actual cause) feed §10.4. *UX:* honest about ambiguity; never fakes certainty.

5. **Timeline Replay** (D3) — synchronized multi-lane scrubber (§13) with a play button and event markers. *UX:* turns "read the RCA" into "watch the failure happen" — the causal cascade becomes visible. Answers *"when did it start / what changed before it?"*

Cross-cutting UX: dark-mode default (on-call at night), keyboard-navigable, deep-linkable URLs (paste an incident link in Slack), WebSocket live-updates so an open incident page refreshes itself.

---

## 18. Reliability Engineering

Pulse watches other systems fail; it must not fail in the same ways it diagnoses.

| Failure mode | Mitigation |
|---|---|
| **High telemetry volume / spikes** | Kafka absorbs bursts; gateway applies **load-shedding** (drop lowest-value signal — sampled metrics before events) and **backpressure** (WebFlux) before OOM. Producers never block sources. |
| **Duplicate events** (Kafka at-least-once) | Deterministic `idempotency_key` everywhere; ClickHouse `ReplacingMergeTree`; Postgres upserts on natural keys (§4). Re-processing is a no-op. |
| **Missing / late data** | Correlation tolerates gaps — a candidate with missing metrics is scored on what's present, not dropped. Late-arriving telemetry (past window) triggers **incremental re-analysis**, versioned via `analysis_results.engine_version`. |
| **Kafka unavailable** | Gateway buffers to a bounded local disk queue and back-pressures; on prolonged outage it returns 503 to the collector (which itself retries/buffers). No data acknowledged-then-lost. |
| **ClickHouse/Postgres down** | Consumers pause (offsets uncommitted) → **replay on recovery**, no loss. Query path degrades gracefully (serve cached/last-known health; incidents read-only). |
| **Intelligence tier down** | Ingest + query keep working (§ principle 7). Incidents queue as `open` events on Kafka and get analyzed on recovery — delayed RCA, not lost. |
| **Partial outage / poison message** | Per-consumer **circuit breakers**; malformed records routed to `pulse.dlq.*` (dead-letter) with the parse error, alerted on, never blocking the stream. |

Mechanisms in play: **retries with exponential backoff + jitter**, **dead-letter queues**, **idempotent consumers**, **circuit breakers** (Resilience4j) on every cross-store call, **bounded queues** everywhere (no unbounded buffer that turns backpressure into OOM), and **meta-observability** — Pulse exports its own health to a *separate* monitor (§ principle 8) so "Pulse is down" is itself detectable.

---

## 19. Security Design

- **Authentication.** Telemetry ingest: **mTLS or signed tenant tokens** on the gateway — every OTLP packet proves its tenant. Human/API access: **OIDC/JWT** (short-lived access + refresh). No anonymous ingest, ever.
- **Authorization.** RBAC (`viewer`, `responder`, `admin`) enforced at api-bff. Tenant scope is derived **from the token, never the request path** — a user of tenant A cannot read `/incidents?tenant=B` because tenant B isn't in their token's claims.
- **Multi-tenant isolation.** `tenant_id` on every row, every Kafka key, every query — enforced in a **repository layer** that injects the tenant filter (defense against a forgotten `WHERE`). Postgres **row-level security** as a backstop. ClickHouse queries always prefix `tenant_id` (also the sort-key prefix, so it's free). *Later:* per-tenant Kafka topics/ClickHouse databases if strong isolation is contractually required.
- **API security.** Rate limiting (dogfood FluxLimit!), input validation against the Avro/OpenAPI schemas, output encoding, request IDs for traceability, no secrets in logs.
- **Encryption.** TLS 1.3 in transit (including internal service-to-service — zero-trust, no "internal is safe"); at-rest encryption on ClickHouse/Postgres/object-store volumes; secrets in a vault (K8s secrets + external secrets operator), never in env files in the repo.
- **Audit.** All state-changing API calls and all RCA feedback are audit-logged (who, what, when) — the observability platform must itself be observable and accountable.

---

## 20. Testing Strategy

| Layer | What / how |
|---|---|
| **Unit** | Scoring functions (§8.3), z-score/MAD stats, change-point detection, rule evaluation, timeline fold — pure functions, property-based tests (e.g. jqwik) for the stats. *These are the correctness core; test them hardest.* |
| **Integration** | Testcontainers spin up real Kafka + ClickHouse + Postgres + Redis; assert an OTLP packet flows end-to-end to a queryable row; assert a synthetic incident produces the expected ranked RCA. |
| **Contract** | Consumer-driven contracts (Pact) between frontend↔api-bff and between producers↔consumers on Kafka schemas; schema-registry compatibility checks in CI block breaking changes (§7.2). |
| **Load** | k6/Gatling against the gateway at target ingest RPS; measure producer lag, p99 ingest latency, and that load-shedding engages gracefully (not falls over) past capacity. |
| **Chaos** | Inject the failures Pulse claims to diagnose — and verify Pulse both *survives* and *correctly diagnoses* them. |

**Chaos / failure-simulation scenarios (double-duty: resilience + RCA accuracy):**
- **Redis slowdown** (toxiproxy latency inject) → assert Pulse stays up AND produces the §14.1 FluxLimit RCA (Redis→429).
- **Database failure / pool exhaustion** → assert consumers pause+replay, no data loss, AND the §8.6 checkout RCA is produced with correct source/victim.
- **Service crash** (kill a pod) → assert dependency graph decays the edge, incident opens, restart events appear in timeline.
- **Latency injection** on a specific hop → assert correlation localizes to *that* hop via traces, not to the whole service.

The chaos suite is the platform's real acceptance test: *a diagnosis tool is only trustworthy if it correctly diagnoses failures we deliberately cause.* Golden-incident regression tests (recorded telemetry → expected RCA) guard against scoring regressions when weights/rules change.

---

## 21. Deployment Strategy

### 21.1 Local (Docker Compose)

One `docker-compose up` brings the full stack: Kafka (KRaft), ClickHouse, Postgres, Redis, schema-registry, gateway, stream-processor, intelligence, api-bff, dashboard, plus a **load-generator** that emits synthetic telemetry from a fake fleet so the UI is populated on first run. This is the developer inner loop and the demo environment.

### 21.2 Production (Kubernetes)

```mermaid
flowchart TB
    ING["Ingress / LB (TLS)"] --> GWsvc["gateway Service"]
    ING --> APIsvc["api-bff Service"]
    GWsvc --> GWdeploy["gateway Deployment\n(HPA: CPU + producer lag)"]
    APIsvc --> APIdeploy["api-bff Deployment (HPA)"]
    GWdeploy --> Ktopic[("Kafka StatefulSet")]
    Ktopic --> SPdeploy["stream-processor Deployment\n(scale = partitions)"]
    SPdeploy --> CHss[("ClickHouse StatefulSet")]
    SPdeploy --> PGss[("Postgres StatefulSet / managed")]
    SPdeploy --> INTdeploy["intelligence Deployment\n(vertical-first)"]
    INTdeploy --> PGss
```

- **Stateless tiers** (gateway, api-bff) → `Deployment` + `HorizontalPodAutoscaler`. Gateway scales on **Kafka producer lag** (custom metric) as well as CPU — lag is the true saturation signal.
- **Stream-processor** → replicas ≈ Kafka partition count (consumer-group parallelism ceiling).
- **Stateful stores** → `StatefulSet` with PVCs (or managed services — managed Postgres/Kafka strongly preferred to avoid operating them).
- **Intelligence** → few replicas, vertical-first (leader does analysis; others standby) — incident volume is low, per-incident depth is high.
- **Ingress** terminates TLS; internal mTLS between tiers (§19).
- **Monitoring:** Pulse exports OTel to a *separate* monitoring path (Prometheus/Grafana or a second Pulse) — meta-observability (§ principle 8).
- **Rollouts:** rolling updates, readiness/liveness probes; because everything replays from Kafka, a bad stream-processor deploy is recoverable by rollback + replay.
- **IaC:** Terraform provisions the cluster, object store (Kafka tiered storage / backups), DNS, secrets; Helm charts per service.

---

## 22. Development Roadmap

Ordered by **engineering value per unit effort** — get a *thin end-to-end slice that produces one real RCA* before breadth.

### MVP (the thin vertical slice that proves the thesis)
1. OTel ingest → gateway → Kafka → ClickHouse (metrics + traces only). *Now data flows.*
2. Change-event ingest (`POST /events` + a deploy webhook). *Now we know what changed.*
3. Rule-based detection + robust-stat (MAD/z-score) anomaly detection. *Now incidents open.*
4. Dependency graph from traces (in-memory + Postgres snapshot).
5. Correlation + RCA v1 (the §8.3 weighted score) → ranked candidates with evidence.
6. Incident Details page + dependency graph view.
> **MVP done = one synthetic incident (the §8.6 checkout case) produces a correct, evidence-backed, ranked RCA in the UI.** That single demo is the whole pitch.

### Version 2 (make it real & trustworthy)
- Logs ingestion + log evidence in RCA. Timeline reconstruction (§12) + change-point onset detection. Replay view (§13). Feedback loop (§10.4) + weight tuning via logistic regression on labels. Multi-tenancy + auth hardening (§19). Incident grouping / alert-storm suppression. Meta-observability.

### Advanced (differentiate)
- ML-augmented detection (forecasting residuals) *once labels exist*. Learned RCA ranking from the feedback corpus. Seasonality-aware baselines. Neo4j swap *if* graph scale demands it. Auto-remediation suggestions ("roll back v2.3.1?"). Cross-incident pattern mining ("this DB pool issue recurs on Fridays").

The discipline: **each phase ships something an engineer would actually use.** No phase is pure infrastructure with no user-visible payoff.

---

## 23. Resume / Interview Positioning

**Weak (avoid):** "Built a monitoring dashboard with Prometheus and Grafana."

**Strong (use):**
> *Designed and built Pulse, an intelligent observability platform that ingests distributed telemetry (metrics, logs, traces via OpenTelemetry) through a Kafka-backed, idempotent ingestion pipeline into ClickHouse, and automatically detects incidents, correlates them against deployment and dependency-graph context, and generates ranked, explainable root-cause hypotheses with evidence chains and confidence scoring.*

**Talking points that signal staff-level thinking (each is a defensible decision in this doc):**
- "I deliberately *didn't* build five microservices — the intelligence tier is a modular monolith because incident volume is low and analysis depth scales vertically; I documented the seams where it splits." *(Shows judgment over resume-driven architecture.)*
- "I reject Neo4j for a 10³-node graph — Postgres CTEs plus an in-memory model, behind an interface I can swap later." *(Right-sizing.)*
- "The confidence score is an honest heuristic, not a fake probability — I built a feedback loop to calibrate it." *(Intellectual honesty — rare and impressive.)*
- "Correlation uses directionality from the dependency graph to distinguish the *source* of a fault from its *victims* — that's the difference between paging the right team and paging ten wrong ones." *(Real distributed-systems insight.)*
- "The chaos suite is the acceptance test: a diagnosis tool is only trustworthy if it correctly diagnoses failures I deliberately inject." *(Testing maturity.)*
- "Everything is replayable from Kafka — recovery is a replay, not a restore." *(Event-sourcing fluency.)*

**Interview framing:** lead with the *problem* (time-to-understanding at 3 a.m.), not the tech list. The architecture is impressive *because* it's justified by the problem, not because it name-drops Kafka.

---

## Appendix A — Key Architectural Decision Records (summary)

| ADR | Decision | One-line rationale |
|---|---|---|
| ADR-1 | ClickHouse over TimescaleDB/Prometheus for telemetry | one analytical engine for all signal types → correlation is one query domain |
| ADR-2 | Modular monolith for intelligence tier | low incident volume; depth scales vertically; avoid premature RPC |
| ADR-3 | Defer Neo4j | graph is small; Postgres CTE + in-memory suffice; swap behind interface later |
| ADR-4 | Kafka as replayable source of truth | recovery = replay; derived stores are materialized views |
| ADR-5 | Statistics before ML | no labels on day one; unsupervised anomaly detection just relocates false positives |
| ADR-6 | Confidence = heuristic, calibrate via feedback | honesty preserves trust; fake probabilities destroy it |
| ADR-7 | Onset via change-point, not alert time | the true story starts before the alert |

*End of document.*
