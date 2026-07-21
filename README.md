<div align="center">

<img src="docs/images/logo.png" alt="Traya" width="220" />

# Traya

**Intelligent observability and incident intelligence for distributed systems.**

Traya ingests OpenTelemetry signals, detects incidents, reconstructs the failure
timeline, and produces evidence-backed root-cause hypotheses with an honest
confidence score.

[![CI](https://img.shields.io/badge/CI-passing-brightgreen)](../../actions/workflows/ci.yml)
[![Integration](https://img.shields.io/badge/integration-weekly-blue)](../../actions/workflows/integration.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
[![Release](https://img.shields.io/badge/release-0.1.0--SNAPSHOT-lightgrey)](../../releases)
[![Java](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/projects/jdk/21/)

</div>

---

## Table of Contents

- [What is Traya?](#what-is-traya)
- [Motivation](#motivation)
- [Core Capabilities](#core-capabilities)
- [Architecture Overview](#architecture-overview)
- [How Traya Works](#how-traya-works)
- [Dashboard Walkthrough](#dashboard-walkthrough)
- [Repository Structure](#repository-structure)
- [Technology Stack](#technology-stack)
- [Integrating Existing Applications](#integrating-existing-applications)
- [FluxLimit Integration](#fluxlimit-integration)
- [Real World Use Cases](#real-world-use-cases)
- [Why This Matters](#why-this-matters)
- [Getting Started](#getting-started)
- [Quick Start](#quick-start)
- [Example Workflow](#example-workflow)
- [API Overview](#api-overview)
- [Screenshots and Diagrams](#screenshots-and-diagrams)
- [Documentation](#documentation)
- [Contributing](#contributing)
- [Roadmap](#roadmap)
- [FAQ](#faq)
- [License](#license)

---

## What is Traya?

Traya is a generic observability platform that ingests telemetry — metrics, logs,
traces, and change events — from any OpenTelemetry-instrumented service, correlates
those signals, detects incidents automatically, reconstructs what happened, and
ranks candidate root causes with an inspectable evidence chain.

Distributed systems are not short on data. They are short on answers. When
something degrades, an on-call engineer answers six questions under time pressure:

> What failed? When did it actually start? What changed? Which service is the
> source and which is a victim? What is the evidence? How confident am I?

Prometheus, Grafana, Loki, Tempo, and Jaeger can all *show* the data needed to
answer those questions. None of them *answer* them. They render; the human
correlates. Traya mechanizes that correlation for the common cases.

### Why dashboards are not enough

A dashboard is a **pull** interface. A human forms a hypothesis by choosing a panel.
It shows *that* a metric moved — never *why*, never whether the service you are
looking at is the cause or a casualty, and never what changed immediately before.
It requires you to already suspect the answer in order to find it.

| Traditional monitoring says | Traya says |
| --- | --- |
| "checkout latency is high" | "checkout latency is high **because** the `redis` hop it depends on is returning errored spans; checkout is the **victim**, redis is the **source**; evidence: 637 error spans in `EVAL`, onset 1.4 min before the symptom; CPU normal (z=-1.4), so this is not resource saturation; **confidence: High (0.87)**" |

The scarce resource Traya optimizes is **engineer time-to-understanding**, not data
volume.

### Why correlation is the hard part

Correlation is hard because the three signal types normally live in three query
engines. Joining a latency metric to the trace span that explains it to the deploy
that caused it means three tools and a human holding timestamps in their head.

Traya makes correlation a single query domain by storing metrics, logs, and traces
in one analytical engine (ClickHouse) and treating **change events as first-class
telemetry**. "What changed just before this broke" is the highest-value correlation
input in practice, and it is the one most observability stacks do not ingest at all.

---

## Motivation

A modern request crosses ten services, three datastores, a cache, a queue, and two
network boundaries. Each emits signals in a different shape:

- **Metrics** — cheap, aggregate, and lossy. They tell you *something* moved.
- **Logs** — precise and high-volume. They tell you what one instance saw.
- **Traces** — structural. They tell you which hop in a request was slow or errored.
- **Deployments and config changes** — the most common trigger of incidents, and
  usually absent from the monitoring stack entirely.
- **Infrastructure events** — evictions, restarts, scaling, node pressure.

Debugging burns hours because these live in separate tools with separate query
languages and separate time pickers. The engineer becomes the join operation. Worse,
the first signal to fire is frequently a *victim*, not a *source* — so investigation
starts at the wrong service and works outward in the wrong direction.

Traya reduces investigation time by doing three things mechanically:

1. **Anchoring on true onset** rather than alert time. The alert fires when a
   threshold is breached; the failure started earlier. Traya records the detected
   onset and searches backward from there.
2. **Using topology to assign blame direction.** A live dependency graph inferred
   from traces distinguishes a failing provider from a suffering consumer.
3. **Attaching evidence to every claim,** including negative evidence that rules
   hypotheses out. No conclusion ships without receipts.

---

## Core Capabilities

### Vendor-neutral telemetry ingestion

OTLP over gRPC (`:4317`) and HTTP (`:8085`), plus a Prometheus remote-write adapter
for existing infrastructure. Sources authenticate per tenant and are never blocked
by Traya — the gateway is reactive (WebFlux), absorbs bursts, and produces to Kafka
at Kafka's pace.

**Why it exists:** lock-in at the ingestion layer poisons everything downstream. One
wire format with context propagation is what makes cross-signal correlation possible
at all.

### Load shedding and backpressure

The gateway sheds the lowest-value signal first under overload rather than running
out of memory. Measured under a k6 load test: 115,482 requests over 50 seconds,
62,029 shed with `429`, 53,453 accepted, `http_req_failed 0.00%`, gateway healthy
afterward.

**Why it exists:** an observability platform that collapses during an incident is
worse than none, because it fails exactly when it is needed.

### Replayable event backbone

Kafka is the in-flight source of truth. Topics: `metrics.events`, `logs.events`,
`traces.events`, `change.events`, `incidents.events`. Every derived store is a
materialized view rebuildable by replaying topics. Traces are keyed by `trace_id` so
all spans of a trace land on one partition in order — no cross-partition shuffle to
assemble a trace.

**Why it exists:** recovery becomes replay. A ClickHouse outage mid-ingest pauses
consumers with offsets uncommitted; on recovery everything replays. Verified with
zero data loss in the chaos suite.

### Automatic incident detection

Rule-based detection with `FOR` sustain clauses, evaluated against robust statistics
— median and MAD baselines with a robust z-score, which are outlier-resistant and
assume no distribution. Rules are ordered, first match wins:

| Rule | Metric pattern | z | Sustain |
| --- | --- | --- | --- |
| `latency-spike` | `*duration*` | 4 | 60s |
| `error-rate-spike` | `*error*` | 4 | 60s |
| `saturation` | `*pool*` | 5 | 60s |
| `overload` | `*rate_limited*` | 4 | 60s |
| `statistical-default` | `*` | 6 | 90s |

**Why no ML:** on day one there are no labels. Unsupervised anomaly detection without
a feedback loop relocates false positives rather than removing them. Traya ships a
feedback table (`rca_feedback`) to build the corpus that makes learned ranking
possible later.

### Incident grouping and alert-storm suppression

A service with an open incident **attaches** new signals instead of spawning a
duplicate. Anomalies on graph-adjacent services collapse into a single incident with
explicit `source` and `victim` roles. When a newly affected service is a provider for
services already affected, existing rows are promoted to `victim` and the new one
becomes `source`.

**Why it exists:** one failure producing forty alerts is a paging problem, not an
observability feature. Severity records how bad an incident got, not how bad it
currently is — recovered series keep their peak.

### Topology-aware correlation

The dependency graph is inferred continuously from parent→child span pairs across
services. Nodes are services and inferred resources (databases, caches, queues);
edges carry weight, error rate, latency, and health, and decay when stale.

Candidates are scored with four weighted terms:

```
score = w_t·Temporal(Δt) + w_g·Topological + w_s·Strength(z) + w_d·Directionality
        0.35              0.25              0.20              0.20
```

- **Temporal** — full credit just before onset, e-folding over five minutes; a
  candidate after onset scores 0.1 inside the settle window, zero beyond it.
- **Topological** — blast-path *membership*, deliberately flat across the dependency
  closure (1.0 inside, 0.35 outside). It answers "could this carry the failure?"
- **Strength** — robust z-score normalized against a saturation point of 8. Change
  events carry no magnitude and score a neutral 0.5.
- **Directionality** — causal direction. A failing **provider** scores 1.0. A
  **change on the symptom's own service** also scores 1.0, because a deploy is the
  most common self-inflicted outage. Another **anomaly** on the same service scores
  0.35 (a co-symptom, usually a second face of the same failure). A **consumer**
  scores 0.15 (a co-victim).

**Why topological and directionality are separated:** an earlier version graded
topology by hop distance, which handed the symptom's own service the maximum score,
then scored causal direction again in the directionality term. The two terms
double-counted proximity, and a knock-on anomaly on the victim outranked the
dependency that actually broke by roughly 0.085. Separating membership from
direction fixed it. Pinned by
`CandidateScorerTest.providerFailureOutranksCoSymptomOnTheVictimService`.

### Analysis from the victim's perspective

Detection is a race. A failing provider's own metric (`redis.command.duration`) can
breach *before* the user-facing symptom it causes (a 429 storm). Analysis that starts
from whichever series breached first will ask "what broke Redis?", search downstream
of a leaf, find nothing, and invert the story.

`IncidentAnalyzer.symptomFor` analyses an incident from its **victim**, whichever
series fired first. Grouping has already labelled the consumer-ward service the
victim, so starting there points the search back down the dependency chain.
First-breach selection remains the fallback for single-service incidents with no
victim row.

Pinned by
`RcaFlowIntegrationTest.incidentIsAnalyzedFromItsVictimEvenWhenTheProviderBreachedFirst`.

### Explainable root cause analysis

Scored candidates are normalized and ranked with a **separation factor** — the gap
between the top candidate and the best candidate blaming a *different* service.
Candidates on the same service corroborate one hypothesis family rather than
competing with it.

```
separation = 1 - (rival / top)
confidence = top × (0.55 + 0.45 × separation)
```

When separation falls below 0.15 the result is reported as **competing hypotheses**
rather than false certainty. Confidence is labelled `High` (≥0.70), `Medium`
(≥0.45), `Low`, or `Competing`.

**Why this is a heuristic and labelled as one:** it is an honest score, not a
calibrated probability. The UI says "Confidence: High (0.87)" with the evidence
attached, never "87% probability". Fake probabilities destroy trust the first time
they are wrong.

### Negative evidence

Signals that stayed normal are collected and displayed as first-class evidence:
`process.cpu.utilization normal (z=-1.4) on fluxlimit — not resource-bound`. Ruling
out the obvious wrong answer is often more valuable than confirming the right one.

### Timeline reconstruction and replay

Every incident carries an event-sourced timeline (`change`, `signal`, `onset`,
`detect`, `attach`, `analyze`) and a replay endpoint that returns aligned
multi-signal frames bucketed at ten seconds across the incident window, so signals
can be scrubbed together against the event sequence.

### Raw telemetry exploration

Metrics, traces and logs are queryable directly — plot any ingested series, search
traces by service, status or duration and read one as a span waterfall, and search
log bodies in a window. Log entries carrying a trace ID link to that trace.

**Why it exists:** automated correlation covers the common cases, not all of them.
An engineer who disagrees with a conclusion, or hits a failure the rules do not
model, needs the underlying evidence without leaving for another tool. Because all
three signals live in one store, that path is a link rather than a context switch.

### Graceful degradation

Losing the intelligence tier degrades Traya to plain monitoring: ingest and query
keep working, incidents queue as Kafka events and are analyzed on recovery. Analyses
that ran without a source record it in `degradedSources`, so a partial answer is
visibly partial. The explorers degrade the same way: a ClickHouse outage returns
empty results rather than failing the page, leaving the control plane usable.

---

## Architecture Overview

### System architecture

```mermaid
flowchart TB
    subgraph Sources["Instrumented services (any language)"]
        A1["FluxLimit"]
        A2["your service"]
        A3["OTel Java agent /<br/>opentelemetry-instrument"]
    end

    OTC["OpenTelemetry SDK / Collector"]
    GW["telemetry-gateway<br/>WebFlux: auth, validate,<br/>normalize, dedup-key, load-shed"]
    K[("Kafka<br/>replayable event backbone")]
    SP["stream-processor<br/>ClickHouse writes,<br/>detector windows"]

    subgraph Storage["Storage layer"]
        CH[("ClickHouse<br/>metrics · logs · spans")]
        PG[("PostgreSQL<br/>control plane")]
        RD[("Redis<br/>hot windows · baselines")]
    end

    subgraph Intel["intelligence (modular monolith)"]
        DET["detection"]
        IS["incident grouping"]
        DEP["dependency graph"]
        COR["correlation"]
        RCA["rca / ranking"]
    end

    API["api-bff<br/>REST + WebSocket"]
    UI["dashboard (React)"]

    Sources --> OTC --> GW --> K --> SP
    SP --> CH
    SP --> RD
    RD --> DET
    DET --> IS
    IS --> COR
    COR --> DEP
    COR --> RCA
    RCA --> PG
    DEP --> PG
    COR -.reads.-> CH
    COR -.reads.-> RD
    COR -.reads.-> PG
    API --> CH
    API --> PG
    UI --> API
    API -. "WebSocket push" .-> UI
```

### Telemetry ingest pipeline

```mermaid
flowchart LR
    M["metrics"] --> GW["telemetry-gateway"]
    L["logs"] --> GW
    T["traces"] --> GW
    E["change events<br/>POST /api/v1/events"] --> GW

    GW --> KM["metrics.events"] --> SP["stream-processor"]
    GW --> KL["logs.events"] --> SP
    GW --> KT["traces.events"] --> SP
    GW --> KE["change.events"] --> REG["registry consumer"]

    SP --> CH[("ClickHouse")]
    SP --> RD[("Redis<br/>detector windows")]
    SP --> DLQ["dlq topics"]
    REG --> PG[("Postgres<br/>events, services")]
```

Metrics are keyed by `tenant:service:metric`, logs and change events by
`tenant:service`, and traces by `trace_id` so a whole trace stays ordered on one
partition. Unparseable records go to a dead-letter topic with the error rather than
blocking the stream.

### Incident analysis flow

```mermaid
sequenceDiagram
    participant D as DetectionLoop
    participant I as IncidentService
    participant C as CorrelationEngine
    participant G as DependencyGraph
    participant R as HeuristicRanker
    participant P as Postgres
    participant W as Dashboard

    D->>D: robust z vs median+MAD baseline
    D->>D: rule match sustained for FOR window
    D->>I: breach(service, series, z, onset)
    I->>I: open, or attach to existing incident
    I->>G: neighbours of affected services
    I->>I: assign source / victim roles
    I->>C: analyze(incident)
    C->>C: symptomFor -> the victim
    C->>P: change events in blast window
    C->>G: 2-hop provider / consumer closure
    C->>C: candidates from changes, metrics, error spans
    C->>C: four-term scoring
    C->>R: scored candidates
    R->>R: normalize, separation factor, confidence
    R->>P: analysis_results + evidence
    P-->>W: WebSocket incident ANALYZED
```

### Storage architecture

```mermaid
flowchart TB
    subgraph CH["ClickHouse — telemetry, append-only, analytical"]
        M["metrics<br/>ReplacingMergeTree<br/>ORDER BY tenant, service, name, ts"]
        L["logs<br/>+ trace_id join key"]
        S["spans<br/>+ bloom_filter on trace_id"]
    end

    subgraph PG["PostgreSQL — control plane, transactional"]
        T["tenants"] --> SV["services"]
        SV --> EV["events (change log)"]
        T --> IN["incidents"]
        IN --> ISV["incident_services (role)"]
        IN --> IE["incident_events (timeline)"]
        IN --> AR["analysis_results"]
        AR --> E["evidence"]
        IN --> F["rca_feedback"]
        SV --> SE["service_edges"]
        IN --> ISR["incident_series"]
    end

    subgraph RD["Redis — hot state, derivable"]
        W["detector windows"]
        B["baselines"]
    end
```

Two stores, two jobs. ClickHouse orders by `(tenant_id, service_name, name, ts)` so
"this series in this window" is a contiguous range scan, with a 14-day TTL and
`LowCardinality` columns. The tenant prefix on the sort key gives tenant isolation on
every query for free. Postgres holds everything relational and transactional, because
analysis needs read-your-writes on the incident. Redis holds only what is rebuildable
from Kafka.

### Deployment architecture

```mermaid
flowchart TB
    subgraph Local["Local — docker compose + gradle bootRun"]
        subgraph Infra["infrastructure/docker/docker-compose.yml"]
            K["kafka :9092"]
            SR["schema-registry :8081"]
            C["clickhouse :8123"]
            P["postgres :5433"]
            R["redis :6379"]
            PR["prometheus :9090"]
            GR["grafana :3000"]
        end
        subgraph Svc["JVM services"]
            G["telemetry-gateway :8085 / :4317"]
            S["stream-processor :8082"]
            I["intelligence :8083"]
            A["api-bff :8084"]
        end
        D["dashboard :5173"]
    end
    Svc --> Infra
    D --> A
```

Four deployables, each with a Dockerfile. `telemetry-gateway` and `api-bff` are
stateless and scale horizontally; `stream-processor` scales on Kafka partition count
and holds only offsets; `intelligence` scales vertically first, because incident
volume is low and it is analysis *depth* that is expensive.

Prometheus and Grafana in the local stack monitor **Traya itself**, on a separate
path — you cannot rely on a down system to report itself down.

---

## How Traya Works

```
Application
    ↓  OpenTelemetry SDK or agent, zero Traya-specific code
OTLP (gRPC :4317 / HTTP :8085)
    ↓  per-tenant bearer token
telemetry-gateway
    ↓  validate → normalize to canonical Signal → deterministic idempotency key
Kafka
    ↓  partitioned, ordered per key, replayable
stream-processor
    ↓  batch writes + rolling detector windows
ClickHouse + Redis
    ↓  robust z-score vs median/MAD baseline, rule match sustained over FOR
Detection
    ↓  open or attach; assign source/victim roles
Incident grouping
    ↓  blast window around detected onset
Correlation
    ↓  candidates scored on time, topology, strength, direction
RCA ranking
    ↓  normalize, separation factor, confidence, evidence chain
Postgres
    ↓  REST + WebSocket
Dashboard
```

**Why each stage exists:**

| Stage | Why it is there |
| --- | --- |
| OpenTelemetry | one wire format with context propagation; without shared trace IDs there is no cross-signal join |
| Gateway | the only synchronous point of contact with your services, so it must never block them; validation and tenant attribution happen once, here |
| Idempotency key | at-least-once delivery is a given; deterministic keys make re-delivery a no-op via `ReplacingMergeTree` and Postgres upserts |
| Kafka | decouples ingest spikes from write throughput and makes recovery equal replay |
| Stream processor | batching is what makes ClickHouse fast; detector windows in Redis are what make detection sub-second |
| Detection | rules give high precision and are human-auditable; robust statistics survive the outliers that break mean and standard deviation |
| Grouping | one failure must produce one incident, not one per affected series |
| Correlation | the blast window bounds the search; the dependency closure bounds the candidates |
| RCA ranking | a list of anomalies is not an answer; ranking plus separation is |
| Postgres | conclusions are relational, transactional, and must be auditable |
| WebSocket | an incident that opens while you are looking at the list should appear without a refresh |

---

## Dashboard Walkthrough

The dashboard is conclusion-first. It never opens on a wall of raw graphs. Sign in by
pasting the output of `make token`; the tenant is derived server-side from the token.

Navigation is grouped by intent. **Monitor** (Overview, Incidents) is where an
on-call engineer lands. **Explore** (Services, Dependencies, Deployments, Metrics,
Traces, Logs) is the raw evidence underneath a conclusion, for the cases automated
analysis does not cover or when you want to check its work.

### Overview

![Overview](docs/images/dashboard-overview.png)

**Purpose.** Answer "is anything broken right now, and what changed?" in one screen.

**Workflow.** The on-call engineer's landing page. Active incidents first; if there
are none, the page says so plainly rather than filling space.

**Elements.** Active incidents list, service health summary, recent change events.
The changes panel sits next to health deliberately — the connection between "we
deployed" and "it broke" is the one an engineer should make before opening anything.

### Incidents

![Incidents](docs/images/incidents.png)

**Purpose.** Triage the incident queue.

**Workflow.** Filter and search across title, affected service, and likely cause.
Each row carries severity, status, affected services with their roles, and the
current top hypothesis, so triage rarely requires opening the incident.

**Elements.** Search box, status filter, per-incident cards showing `Likely cause`
and affected services.

### Incident Detail

![Incident detail](docs/images/incident-detail.png)

**Purpose.** Understand a single failure completely.

**Workflow.** Read the conclusion, check the evidence, decide whether you agree, and
give feedback. Deep-linkable — paste the URL into Slack and a colleague lands on the
same view. Routes: `/incidents/:id`, `/incidents/:id/rca`, `/incidents/:id/replay`.

**Elements.**

- **Conclusion** — top hypothesis, confidence value and label, competing-hypotheses
  warning when separation is tight.
- **Ranked candidates** — every candidate with its normalized score and evidence.
- **Ruled out** — negative evidence, shown as prominently as positive.
- **Evidence graph** — the `symptom ← candidate ← signals` DAG, rendered with React
  Flow.
- **Timeline** — the event sequence from first change to analysis.
- **Was this correct?** — the `rca_feedback` loop that builds the calibration corpus.

### Timeline Replay

![Timeline replay](docs/images/timeline-replay.png)

**Purpose.** See the failure unfold rather than reading its summary.

**Workflow.** Scrub across the incident window with all signals aligned on one time
axis and timeline events marked, so "the deploy landed, then the pool drained, then
latency moved" is visible as a shape instead of inferred from timestamps.

**Elements.** Multi-lane synchronized chart (D3) fed by `/replay`, ten-second buckets
across the incident window. Rendered as a tab within Incident Detail.

### Dependencies

![Dependency graph](docs/images/dependency-graph.png)

**Purpose.** Show the live topology Traya inferred, and where health is degraded.

**Workflow.** Confirm the blast path. When an RCA names a provider, this is where you
verify the edge exists and see how much traffic crosses it.

**Elements.** React Flow canvas of services and inferred resources, edges weighted by
call volume and coloured by health, node selection panel, entry-point and
leaf-dependency markers, legend. Nothing here is configured — it is all inferred from
spans.

### Services

![Services](docs/images/services.png)

**Purpose.** The service inventory with rolling health.

**Workflow.** Answer "what does Traya know about, and what does it think of it?" —
useful when verifying that a new integration is actually reporting.

**Elements.** Filterable table of service, environment, health score, status, and
open incidents.

### Deployments

![Deployments](docs/images/deployments.png)

**Purpose.** The full change log, not just the recent slice shown on Overview.

**Workflow.** Answer "what shipped, and when" directly. Deploys, config edits,
feature flags and infrastructure events are the same class of signal to Traya — a
change close to an incident's onset is a candidate cause, and this is where you read
the record that correlation searches.

**Elements.** Type filter (deploys, config, infra, flags), free-text filter over
service and version, newest first with both absolute time and age.

### Metrics

![Metrics explorer](docs/images/metrics-explorer.png)

**Purpose.** Plot any ingested metric over a window.

**Workflow.** Check the detector's own input. Detection runs a robust z-score against
the median of exactly this series, so when a rule fires — or fails to — this is where
you see why.

**Elements.** Service and metric pickers populated from what has actually been
ingested, range selector, one line per emitting service on a shared axis, and a
crosshair that reads every series at the same instant. The step is chosen to land
near 200 points, and the bucket size is displayed rather than hidden.

### Traces

![Trace explorer](docs/images/trace-explorer.png)

**Purpose.** Find a request and see which hop cost the time.

**Workflow.** Search by service, error status or minimum duration, then open a trace
to read its waterfall. A span's indentation is its call depth, so "the API waited on
payment, which waited on Redis" is structural rather than inferred from timestamps.

**Elements.** Search table showing root service and operation, duration, span and
service counts, and error count. The detail view renders a span waterfall coloured by
service, with errored spans marked. Spans whose parent is outside the window are
treated as roots, so a partial trace still renders.

### Logs

![Log explorer](docs/images/log-explorer.png)

**Purpose.** Free-text search across log bodies in a window.

**Workflow.** The last mile of an investigation, once RCA has named a service and you
want the message it emitted. Entries carrying a trace ID link straight to that
trace — the metrics-to-traces-to-logs join that normally costs three tools.

**Elements.** Service, severity and range filters, debounced body search, and a dense
monospace result list. Severity matching is case-insensitive because OTel
`SeverityText` is free-form and varies by SDK.

### Settings

![Settings](docs/images/settings.png)

**Purpose.** Show the session, local preferences, and the configuration that produced
your last RCA.

**Workflow.** An engineer reading a confidence score needs to know which weights and
thresholds generated it. Those values are read live from the running intelligence
tier rather than copied into documentation that can drift.

**Elements.** Tenant, role and token expiry read from the token; sign out; sidebar
default; a control to clear pinned and recent incidents. Then, read-only: the RCA
engine version, the four scoring weights, and every detection rule with its metric
glob, z threshold and sustain window.

---

## Repository Structure

A monorepo. Services share the telemetry model, the Avro schemas, and CI; a polyrepo
would desynchronize the contracts.

```
traya/
├── libs/
│   ├── telemetry-model/       canonical Signal, idempotency and partition keys
│   ├── schema/                Avro schemas, registry client, topic names
│   └── common-security/       tenant token resolution (JWT), test fixtures
├── services/
│   ├── telemetry-gateway/     WebFlux; OTLP gRPC + HTTP, Prom remote-write,
│   │                          change events, auth, load shedding, Kafka publish
│   ├── stream-processor/      Kafka consumers → ClickHouse batches, detector
│   │                          windows, DLQ
│   ├── intelligence/          modular monolith
│   │   ├── app/               wiring, controllers, detection loop, incident
│   │   │                      lifecycle, service registry
│   │   ├── detection/         rules, series state, severity
│   │   ├── dependency/        graph, edge extraction, health
│   │   ├── correlation/       candidates, scoring, evidence, robust stats
│   │   ├── rca/               ranking, confidence, engine version
│   │   └── timeline/          registered module, no sources yet
│   └── api-bff/               REST query fan-out, WebSocket push, auth
├── frontend/dashboard/        React + TypeScript + Tailwind, React Flow, D3
├── infrastructure/
│   ├── docker/                compose stack, ClickHouse and Kafka init, Grafana
│   ├── migrations/            ClickHouse DDL, Flyway Postgres migrations
│   ├── k6/                    gateway load profile
│   ├── kubernetes/            placeholder, not yet populated
│   └── terraform/             placeholder, not yet populated
├── contracts/pacts/           consumer-driven contract between dashboard and bff
├── scripts/
│   ├── chaos/                 load-shed and store-outage injection
│   └── scenarios/             FluxLimit Redis slowdown, end to end
└── docs/                      chaos suite, reference integrations
```

### Module responsibilities and dependencies

| Module | Owns | Depends on | Notes |
| --- | --- | --- | --- |
| `telemetry-model` | the canonical `Signal`, idempotency and partition keys | nothing | the spine; every service depends on it, so a schema change is one PR with one blast radius |
| `schema` | Avro schemas, subject naming, registry registration | `telemetry-model` | compatibility enforced by `SchemaCompatibilityTest` |
| `common-security` | tenant resolution from signed tokens | nothing | ships test fixtures so every service tests auth the same way |
| `telemetry-gateway` | the ingest edge | model, schema, security | the only reactive service; the rest is MVC on virtual threads |
| `stream-processor` | durable writes and hot windows | model, schema | stateless apart from Kafka offsets |
| `intelligence/*` | detection, topology, correlation, ranking | model, security | sub-modules sit behind interfaces (`DependencyGraph`, `CorrelationEngine`, `RootCauseRanker`) — each is a future service boundary |
| `api-bff` | the query surface and live push | model, security | no business logic; fan-out and shaping only |
| `dashboard` | presentation | the `api-bff` contract | pinned by a Pact contract test on both sides |

**Why intelligence is one deployable.** Correlation, RCA, and the dependency graph
are chatty and share a rich in-memory world model. Incident volume is low — tens per
day — and it is analysis depth that is expensive, which scales vertically. Splitting
on day one would trade method calls for RPCs and local transactions for distributed
ones, with no scaling benefit. The documented split point is when the graph outgrows
one process's memory, or when ranking needs a runtime the rest does not.

---

## Technology Stack

### Backend

| Choice | Why | Tradeoff accepted |
| --- | --- | --- |
| **Java 21** | virtual threads make blocking query fan-out cheap without reactive complexity | higher baseline memory than Go or Rust |
| **Spring Boot 3.4** | mature ecosystem for Kafka, JDBC, security, actuator | framework weight |
| **Spring WebFlux** (gateway only) | the ingest edge is I/O-bound fan-in; Reactor backpressure maps directly onto "absorb bursts, produce at Kafka's pace" | reactive code is harder to debug, so it is confined to the gateway |
| **Kafka** | partitioned, replayable, ordered per key — exactly the ingest and replay model | operationally heavy |
| **Avro + Schema Registry** | additive-only evolution, enforced in CI | an extra moving part locally |

### Storage

| Choice | Why | Tradeoff accepted |
| --- | --- | --- |
| **ClickHouse** | one analytical engine for metrics, logs, and spans makes correlation a single query domain; columnar compression and fast time-window scans over high-cardinality data | not transactional; append-only with `ReplacingMergeTree` dedup |
| **PostgreSQL** | relational, transactional, strongly consistent — the correct boring choice for incidents, evidence, and analysis | none serious for this role |
| **Redis** | sub-millisecond detector windows and baselines | not durable, which is fine because all of it is derivable from Kafka |

### Telemetry

| Choice | Why |
| --- | --- |
| **OpenTelemetry** | vendor-neutral, covers all three signals, and carries the context propagation that makes correlation possible |
| **Prometheus remote-write** | accepted as a legacy *input* adapter so existing infrastructure can feed Traya without re-instrumentation |
| **Prometheus + Grafana** | meta-observability for Traya itself, on a deliberately separate path |

### Frontend

| Choice | Why |
| --- | --- |
| **React 18 + TypeScript** | a typed contract against the BFF, shared with the Pact test |
| **Tailwind CSS 4** | consistency without a component library's weight |
| **React Flow** (`@xyflow/react`) | the dependency and evidence views are node-edge canvases |
| **D3** | the synchronized replay scrubber is bespoke; only this needs D3 |
| **Vite + Vitest** | fast dev loop, tests in the same runtime as the app |

### Testing and quality

| Tool | Role |
| --- | --- |
| **JUnit 5 + Testcontainers** | integration tests run against real Kafka, ClickHouse, Postgres, and Redis, not mocks |
| **Pact** | consumer-driven contract between the dashboard and `api-bff`, verified on both sides |
| **Golden incident regression test** | a fixed incident whose ranking must not drift when scoring changes |
| **k6** | gateway load and load-shed verification |
| **Spotless (Palantir) + Checkstyle** | formatting and static analysis, enforced in CI |
| **Prettier + ESLint** | the same for the frontend |

---

## Integrating Existing Applications

Traya contains **no project-specific logic**. Any service that speaks OpenTelemetry
integrates the same way and gets the same explainable RCA. The reference integrations
below are telemetry *producers*, not couplings — nothing in Traya knows their names.

### The integration pattern

Six steps, none of which touch Traya's source:

1. **Export OTLP to the gateway.** Point traces and metrics at
   `http://<host>:8085/v1/{traces,metrics}` or gRPC `:4317` with
   `Authorization: Bearer <ingest-token>`. Use the OTel SDK, the Java agent, or
   `opentelemetry-instrument` — Traya cannot tell the difference.
2. **Trace the failing hop as its own service.** The dependency graph is built from
   parent→child span pairs *across services*. If Redis, an OCR service, or a vector
   database is a distinct span with its own service name, Traya infers the
   `caller → provider` edge and directionality can rank it as the source.
3. **Emit the user-facing symptom as a gauge** that spikes under fault — a 429 rate,
   an upload latency, a queue depth. Traya baselines the window median, so a gauge
   moving off a steady baseline reads cleanly. A monotonic counter does not.
4. **Emit a saturation metric that stays flat** — CPU or memory — so Traya can report
   negative evidence and rule out the obvious wrong answer.
5. **Inject the fault long enough** to clear the detection `FOR` window, roughly
   60–90 seconds.
6. **Assert the RCA.** Poll until an analyzed incident's top hypothesis names the true
   source. `scripts/scenarios/lib.sh::assert_top_hypothesis` does exactly this.

### Principles learned building these integrations

- **Only mark the faulting service's spans `ERROR`.** A 429 is the expected
  rate-limit response, not a server fault. Error status belongs on the hop that
  actually failed. This is semantic accuracy, not score management.
- **Emit every signal you have, including co-symptoms.** A throughput metric that
  collapses during an outage is an effect, and Traya ranks it below the dependency
  that failed. An integration that withholds data to get the right answer is not an
  integration.
- **Keep the injected fault on a store isolated from Traya's own.** FluxLimit runs
  against a dedicated Redis on `:6380`, so slowing it never perturbs Traya's detector
  windows on `:6379`.

### Status of the reference integrations

| Integration | Fault | Status |
| --- | --- | --- |
| **FluxLimit** | Redis slowdown → fail-closed → 429 storm | **Implemented**, self-asserting, runs weekly in CI |
| **FlowSight** | `receipt-ocr` degradation → upload latency | Documented plan, not yet implemented |
| **ClearClause** | Qdrant latency → Celery backlog | Documented plan, not yet implemented |

**FlowSight** (planned) is a Spring backend calling a Python `receipt-ocr` service
over synchronous HTTP with a Tesseract fallback. When `receipt-ocr` stalls, upload
latency climbs because each upload waits out the OCR timeout before falling back.
Integration is zero-app-code via the OTel Java agent on the backend and
`opentelemetry-instrument` on the OCR service. Expected verdict: symptom is upload
latency on `flowsight-backend` (victim), source is errored spans on `receipt-ocr`,
negative evidence rules out the database and API.

**ClearClause** (planned) is FastAPI plus Celery on a Redis broker with Qdrant, and
already ships `opentelemetry-instrumentation-fastapi`, so half the plumbing exists.
Pointing the existing exporter at Traya's gateway and adding the Celery and Redis
instrumentations is the whole integration. Expected verdict: symptom is RAG task
latency on `clearclause`, source is slow `qdrant.search` spans, negative evidence is
flat worker CPU.

Full detail: [docs/reference-integrations.md](docs/reference-integrations.md).

---

## FluxLimit Integration

FluxLimit is a Java distributed rate-limiting library backed by Redis token buckets,
configured to fail closed. It is Traya's implemented reference integration and its
end-to-end proof.

### Why observability matters for distributed rate limiting

A rate limiter sits on the request path of everything. When its backing store slows
down, a fail-closed limiter converts store latency into user-visible `429`s across
every endpoint at once. The symptom appears everywhere; the cause is one hop deep and
invisible from the application's own metrics. This is precisely the class of failure
where a dashboard shows forty red panels and none of them say "Redis".

It is also a genuinely hard test for causality direction, because the store's own
latency metric frequently breaches *before* the 429 storm it causes.

### What FluxLimit emits

All instrumentation is additive and lives in the example application, behind config.
No Traya-specific code:

| Component | Emits |
| --- | --- |
| `TrayaTelemetry` | two OTel SDKs — service `fluxlimit` and service `redis` — exporting OTLP to the gateway |
| `RedisTelemetryStore` | decorates the store: a `fluxlimit` client span whose child `redis` server span carries the errored hop when a command exceeds its timeout. This is what creates the `fluxlimit → redis` edge and the source evidence |
| `HttpTelemetryFilter` | roots each request in a `fluxlimit` span; emits `fluxlimit.rate_limited` (the 429 gauge, the user-facing symptom), `fluxlimit.requests` (throughput, a co-symptom), and `process.cpu.utilization` (flat, for negative evidence) |
| store instrumentation | `redis.command.duration`, mean command latency on the `redis` service — the same telemetry a Redis exporter would emit |

### How Traya consumes it

Nothing special. OTLP arrives at the gateway with a tenant token, is normalized to
`Signal`, keyed, and published to Kafka. The stream processor writes spans and
metrics to ClickHouse and updates detector windows in Redis. The dependency graph
extracts the `fluxlimit → redis` edge from the cross-service parent/child span pair.

### How the bottleneck is detected and explained

1. `redis.command.duration` and `fluxlimit.rate_limited` both breach their rules —
   `latency-spike` and `overload` respectively.
2. Grouping collapses them into one incident. `redis` provides for `fluxlimit`, so
   `redis` is labelled **source** and `fluxlimit` **victim**.
3. `IncidentAnalyzer.symptomFor` selects the **victim** as the symptom, even though
   the provider's series breached first. The search now runs *down* the dependency
   chain instead of off the end of a leaf.
4. Correlation gathers candidates in the blast window: errored `redis` spans, the
   throughput collapse on `fluxlimit`, CPU, and any change events.
5. Scoring separates blast-path membership from causal direction. The provider's
   errored spans score 1.0 on directionality; the throughput collapse on the victim
   scores 0.35 as a co-symptom.
6. Ranking normalizes, computes separation against the best candidate blaming a
   different service, and assigns confidence.

### End-to-end example incident

Run it:

```sh
make up
scripts/scenarios/fluxlimit-redis-slowdown.sh
```

The script warms up healthy traffic, issues `CLIENT PAUSE` against FluxLimit's
dedicated Redis for about 110 seconds, and lets commands exceed the 100 ms timeout so
the limiter fails closed into a 429 storm. It resets only its own services' state
first, so a second run inside the correlation window does not inherit the first.

Observed result from a real run:

```
incident      inc_…  status=analyzed  severity=high
symptom       fluxlimit                          (victim, analysed from here)
source        redis                              (provider)

top hypothesis
  637 error spans in redis 'EVAL'                score 0.873   Confidence: High

competing? no

ranked candidates
  637 error spans in redis 'EVAL'                0.873
  fluxlimit.requests z=-100                      0.779   (co-symptom on the victim)

ruled out
  process.cpu.utilization normal (z=-1.4) on fluxlimit — not resource-bound
```

The script exits non-zero if the top hypothesis does not name Redis, so this is a
test, not a demo.

**Traya changes this integration required:** one general detection rule (`overload`,
on `*rate_limited*`) and the scoring correction described above. Both are general
fixes. Neither is scenario-specific tuning, and no FluxLimit-specific code exists
anywhere in Traya.

---

## Real World Use Cases

| Scenario | What the engineer normally sees | What Traya adds |
| --- | --- | --- |
| **Cache or store latency** | 429s or timeouts across every endpoint at once | ranks the store's errored spans above the application's own collapsed throughput; the store is source, the app is victim; CPU ruled out explicitly |
| **Deployment regression** | latency climbs a few minutes after a release nobody connects to it | change events are first-class candidates, and a change on the symptom's own service scores full directionality; the timeline starts at the deploy |
| **Database pool exhaustion** | one service is slow, its callers are slow, everything looks slow | the `saturation` rule fires on `*pool*` at z≥5; the dependency closure bounds candidates so callers rank as co-victims, not suspects |
| **Downstream dependency degradation** | the service you are paged for is healthy by its own metrics | topology walks two hops down; the failing provider outranks every symptom on the victim |
| **Queue or worker backlog** | depth grows, no single component looks wrong | backlog gauge is the symptom, flat worker CPU becomes negative evidence, the slow provider is the ranked source |
| **Alert storm from one fault** | forty alerts, one cause | grouping attaches related signals into one incident with roles instead of paging per series |
| **Partial telemetry loss** | gaps make you distrust the whole picture | correlation scores on present evidence and records what was unavailable in `degradedSources`, so a partial answer is visibly partial |

Traya does not claim to diagnose every failure. It mechanizes the common,
high-frequency cases where the answer is derivable from timing, topology, magnitude,
and change history — and it says so honestly, with a confidence label and competing
hypotheses, when the evidence does not separate.

---

## Why This Matters

Cloud-native architectures multiplied the number of places a request can fail while
keeping the number of engineers on call the same. Microservices turned a stack trace
into a distributed systems problem. Platform and SRE teams absorbed the difference,
and the cost shows up as time.

- **MTTD** improves when detection is statistical and sustained rather than
  threshold-and-hope. Robust baselines catch degradations that fixed thresholds miss
  and ignore the spikes that make fixed thresholds noisy.
- **MTTR** is dominated by *understanding*, not repair. Rolling back a deploy takes
  two minutes; deciding that the deploy is the cause takes forty. Traya attacks the
  forty.
- **Developer productivity** compounds. Every hour not spent joining three query
  engines by hand is an hour of engineering, and every incident with a recorded
  evidence chain is a corpus entry rather than tribal knowledge.

Observability stopped being a luxury when the number of services exceeded the number
of people who could hold the system in their head. The remaining question is not
whether to collect telemetry — everyone does — but whether anything turns it into an
answer.

---

## Getting Started

### Prerequisites

| Requirement | Version |
| --- | --- |
| Java | 21 |
| Docker + Compose | current |
| Node | 22 |
| pnpm | 11.1.2 (pinned via `packageManager`) |

### Installation

```sh
git clone <repository-url> traya
cd traya

make hooks    # commit-style and formatting git hooks
make secret   # generate the local JWT signing key into .env
make up       # kafka, schema-registry, clickhouse, postgres, redis, prometheus, grafana
make seed     # insert the local dev tenant
```

`make up` also creates Kafka topics, applies the ClickHouse DDL, and runs Flyway
migrations against Postgres.

### Configuration

`api-bff` and `intelligence` **refuse to start without `TRAYA_AUTH_SECRET`**. There
is no default key. Export the local one before running either service:

```sh
set -a; . ./.env; set +a
```

| Variable | Purpose |
| --- | --- |
| `TRAYA_AUTH_SECRET` | JWT signing key shared by `api-bff` and `intelligence`, minimum 32 bytes |
| `TRAYA_INGEST_TOKENS` | ingest tokens as `token=tenant,...`; locally `local-dev-token` |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` / `POSTGRES_DB` | control-plane credentials |
| `CLICKHOUSE_USER` / `CLICKHOUSE_PASSWORD` / `CLICKHOUSE_DB` | telemetry store credentials |

Compose defaults match `.env.example`; copy it to `.env` to override.

### Running the services

Each runs from Gradle in its own shell, with `.env` exported:

```sh
./gradlew :services:telemetry-gateway:bootRun    # :8085, OTLP gRPC :4317
./gradlew :services:stream-processor:bootRun     # :8082
./gradlew :services:intelligence:app:bootRun     # :8083
./gradlew :services:api-bff:bootRun              # :8084
pnpm --filter @traya/dashboard dev               # :5173
```

### Local endpoints

| Component | Address |
| --- | --- |
| Dashboard | http://localhost:5173 |
| api-bff | :8084 |
| intelligence | :8083 |
| stream-processor | :8082 |
| telemetry-gateway | :8085, OTLP gRPC :4317 |
| Kafka / schema-registry | :9092 / :8081 |
| ClickHouse / Postgres / Redis | :8123 / :5433 / :6379 |
| Prometheus / Grafana | :9090 / :3000 |

### Verification

```sh
make test     # unit + Testcontainers integration tests
make lint     # Spotless, Checkstyle, Prettier, ESLint
make build    # full Gradle build
make chaos    # gateway load-shed and store-outage injection
make down     # stop the stack
```

---

## Quick Start

```sh
make up && make seed && make secret
set -a; . ./.env; set +a
```

Start the gateway, stream-processor, intelligence, and api-bff, then open the
dashboard and sign in with `make token`.

Send a metric:

```sh
curl -X POST http://localhost:8085/telemetry/metrics \
  -H 'Authorization: Bearer local-dev-token' \
  -H 'Content-Type: application/json' \
  -d "[{\"serviceName\":\"checkout\",\"name\":\"http.server.duration\",
       \"timestampUnixNano\":$(date +%s)000000000,\"value\":512.0}]"
```

The body is an array of signals, and `202 {"accepted":1,"shed":0}` confirms it reached
Kafka. This JSON endpoint exists for testing and demos; OTLP is the real integration
surface.

Record a deployment — the highest-value correlation input, and one that belongs in
your CI pipeline after every release:

```sh
curl -X POST http://localhost:8085/api/v1/events \
  -H 'Authorization: Bearer local-dev-token' -H 'Content-Type: application/json' \
  -d '{"service":"payment","event_type":"deploy","version":"2.3.1",
       "occurred_at":"2026-01-16T10:00:00Z","idempotency_key":"deploy:payment:2.3.1"}'
```

Produce a real incident end to end:

```sh
scripts/scenarios/fluxlimit-redis-slowdown.sh
```

Watch it appear in the dashboard without refreshing — incidents are pushed over
WebSocket as they open, update, and complete analysis.

---

## Example Workflow

A complete incident, from change to conclusion.

**10:00:00 — a deploy lands.** CI posts to `/api/v1/events`. The change is written to
Postgres and becomes a correlation candidate for the next fifteen minutes.

**10:01:10 — a signal moves.** `db.pool.pending` on `payment` drifts. The
stream-processor updates the Redis detector window; the robust z-score against the
median/MAD baseline reaches +4. The `saturation` rule requires z≥5 sustained for 60s,
so nothing fires yet.

**10:02:00 — onset.** `http.server.duration` on `checkout` breaks from its baseline.
This timestamp is recorded as **onset**, and it is what correlation anchors on — not
the alert time two minutes later.

**10:04:00 — detection.** The sustain window clears and `latency-spike` fires.
`IncidentService` finds no open incident for `checkout` and opens one, writing a
`victim` role. `payment` breaches moments later; because `payment` provides for
`checkout`, it attaches to the same incident and is promoted to **source**. One
incident, two services, explicit roles — not two pages.

**10:04:02 — correlation.** `symptomFor` selects `checkout`, the victim. The blast
window is queried across three sources: change events from Postgres, series
statistics from Redis, and errored spans from ClickHouse. Candidates: the `payment`
deploy, the pool saturation on `payment`, the latency on `checkout` itself, and flat
CPU on both.

**Scoring.** The deploy scores high on temporal (four minutes before onset) and full
directionality (a change on a service in the blast path). The pool metric on
`payment` scores 1.0 directionality as a failing provider. `checkout`'s own latency
scores 0.35 — a co-symptom of the failure, not its cause. CPU becomes negative
evidence.

**Ranking.** Separation is computed against the best candidate blaming a *different*
service. The gap is wide, so this is not reported as competing, and confidence lands
in the `High` band.

**The engineer sees**, on one screen: the conclusion, the ranked candidates with
scores, the evidence graph, "CPU normal — not resource-bound" under *Ruled out*, and
a timeline that starts at the deploy rather than the alert. The decision to roll back
takes seconds, and the feedback button records whether the call was right.

---

## API Overview

REST for query and command, WebSocket for live push. Everything is versioned under
`/api/v1` and **tenant-scoped from the auth token, never from the URL**.

### Query surface — `api-bff` (:8084)

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/api/v1/incidents` | list with filters and cursor pagination |
| `GET` | `/api/v1/incidents/{id}` | detail including the latest analysis |
| `GET` | `/api/v1/incidents/{id}/timeline` | event-sourced timeline |
| `GET` | `/api/v1/incidents/{id}/replay` | aligned multi-signal frames, ten-second buckets |
| `POST` | `/api/v1/incidents/{id}/feedback` | RCA verdict for calibration |
| `GET` | `/api/v1/services` | discovered services with rolling health |
| `GET` | `/api/v1/services/{id}/health` | health detail and key signals |
| `GET` | `/api/v1/changes` | change log, filterable by service and type |
| `GET` | `/api/v1/dependencies` | dependency graph nodes and edges |
| `GET` | `/api/v1/settings` | live engine version, scoring weights, detection rules |
| `WS` | `/api/v1/stream/incidents` | live `OPENED` / `UPDATED` / `ANALYZED` / `RESOLVED` |

### Telemetry explorers — `api-bff` (:8084)

Raw reads over ClickHouse. Every predicate is a bound parameter and every query is
prefixed by the tenant from the token, which is also the leading column of the sort
key. A ClickHouse outage degrades these to empty rather than failing the page.

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/api/v1/logs` | log search — service, severity, body text, window |
| `GET` | `/api/v1/metrics/names` | metric names actually ingested, per service |
| `GET` | `/api/v1/metrics/series` | bucketed series, one per emitting service |
| `GET` | `/api/v1/traces` | trace search — service, status, minimum duration |
| `GET` | `/api/v1/traces/{traceId}` | every span of one trace, ordered for a waterfall |

### Ingest surface — `telemetry-gateway` (:8085, gRPC :4317)

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/v1/metrics`, `/v1/logs`, `/v1/traces` | OTLP over HTTP |
| `POST` | `/telemetry/{type}` | simplified JSON ingest for testing |
| `POST` | `/api/v1/write` | Prometheus remote-write adapter |
| `POST` | `/api/v1/events` | change events — deploys, config, flags, infra |

### Errors

One envelope everywhere:

```json
{
  "error": {
    "code": "INCIDENT_NOT_FOUND",
    "message": "No incident inc_9999 for tenant acme",
    "request_id": "req_..."
  }
}
```

The dashboard and BFF share a Pact contract verified on both sides, so a breaking
response change fails CI rather than the browser.

---

## Screenshots and Diagrams

Captures live in `docs/images/`. Each is a manual capture against a stack running the
FluxLimit scenario, which produces a realistic incident rather than empty state.

| File | Capture |
| --- | --- |
| `logo.png` | project mark, square, transparent background |
| `dashboard-overview.png` | Overview with at least one active incident and recent changes populated |
| `incidents.png` | Incidents list with mixed severities and a search term applied |
| `incident-detail.png` | Incident Detail showing conclusion, confidence label, and ranked candidates |
| `root-cause-analysis.png` | the ranked-candidates and *Ruled out* panels, scrolled to show negative evidence |
| `evidence-graph.png` | the evidence DAG expanded, symptom through candidate to signals |
| `timeline-replay.png` | replay scrubber mid-window, multiple series aligned, event markers visible |
| `dependency-graph.png` | dependency canvas with a degraded edge and a node selected |
| `services.png` | Services table with health values spanning healthy and degraded |
| `deployments.png` | Deployments filtered to deploys, several services represented |
| `metrics-explorer.png` | a metric with a visible anomaly, crosshair reading two services |
| `trace-explorer.png` | a trace waterfall with an errored leaf span, three services deep |
| `log-explorer.png` | logs filtered to errors, at least one row carrying a trace link |
| `settings.png` | Settings scrolled to the detection rules table |
| `incident-lifecycle.png` | annotated diagram: change through detection, grouping, correlation, ranking |
| `telemetry-flow.png` | annotated ingest path from SDK to ClickHouse |
| `architecture.png` | rendered system architecture for use outside GitHub |

---

## Documentation

| Document | Contents | Status |
| --- | --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | the authoritative design: components, data, API, reliability, security, ADRs | current |
| [PLAN.md](PLAN.md) | the executable roadmap and issue breakdown | current |
| [docs/reference-integrations.md](docs/reference-integrations.md) | the integration pattern and per-service scenarios | current |
| [docs/chaos-suite.md](docs/chaos-suite.md) | failure coverage map and observed results | current |
| `docs/development.md` | local workflow and conventions | planned |
| `docs/deployment.md` | production deployment and operations | planned |
| `docs/api.md` | full endpoint reference | planned |
| `CONTRIBUTING.md` | contribution guide | planned |
| `docs/adr/` | decision records, currently summarized in ARCHITECTURE.md Appendix A | planned |

> `ARCHITECTURE.md` and `PLAN.md` still refer to the project as **Pulse**, its
> original name. The code, packages, and artifacts use **Traya**. The rename is
> incomplete in those documents only.

---

## Contributing

Contributions are welcome. The bar is a production codebase, not a demo.

### Workflow

1. Open an issue describing the problem before writing code. Design changes need an
   ADR against `ARCHITECTURE.md`, which records decisions already made rather than
   options to revisit.
2. Branch from `main`.
3. Run `make hooks` once — commit-message and formatting hooks are enforced.
4. Keep each commit to one logical change. Subjects are imperative, lowercase, and at
   most seven words.
5. Open a pull request describing the engineering decision and its production impact.

### Definition of done

A change is complete when all of the following hold:

- **Implementation** meets the issue's acceptance criteria, behind an interface if a
  second implementation is foreseeable.
- **Tests** exist — unit for logic, Testcontainers for integration. Changes to
  intelligence must update the golden-incident regression test.
- **Documentation** reflects the change; a new decision has an ADR.
- **Metrics** are exposed, because every feature is itself observable.
- **Errors** are handled and surfaced through the standard envelope. No silent
  catches.
- **Failure scenarios** are addressed where the change touches the ingest or analysis
  path: retry, idempotency, backpressure, dead-lettering, and a known degradation
  path.
- **Local environment works** — `make up` plus the feature runs end to end, and CI is
  green.

### Code standards

Comments are exceptional, not expected. Write one only when it carries information
the code cannot: a non-obvious algorithmic decision, a concurrency guarantee, a
protocol assumption, a business invariant, or a deliberate tradeoff with a known
ceiling. Formatting is enforced by Spotless, Checkstyle, Prettier, and ESLint, so it
is not a review topic.

---

## Roadmap

Ordered by when the prerequisites exist, not by preference.

- **Kubernetes and Terraform substrate.** Manifests and provisioning to match the
  four-deployable topology already built as container images.
- **Timeline module extraction.** Timeline and replay assembly currently live in
  `api-bff`; the `timeline` module is registered and reserved for them.
- **Additional reference integrations.** FlowSight and ClearClause are surveyed and
  documented; implementing them proves genericity beyond a single producer.
- **Learned RCA ranking.** Replace the heuristic weights with a model trained on
  `rca_feedback`. Only then does confidence become a calibrated probability.
- **ML anomaly detection.** Per-metric forecasting with residual scoring, once the
  feedback loop has produced labels. Not before — unsupervised detection without
  labels relocates false positives rather than removing them.
- **Predictive failure signals.** Leading indicators such as pool saturation slope
  and queue-lag acceleration, to warn before a breach.
- **Remediation suggestions.** "Roll back v2.3.1?" behind approval, and later guarded
  automation for well-understood failure classes.
- **Multi-tenancy hardening.** Per-tenant isolation tiers, quotas, and usage
  metering.
- **Scale.** ClickHouse and Kafka tiered storage; a dedicated graph store if the
  dependency graph outgrows one process.

---

## FAQ

**How is this different from Prometheus and Grafana?**
They are complementary, and Traya uses them to monitor itself. Prometheus stores and
alerts on metrics; Grafana renders them. Neither joins metrics to traces to
deployments, neither knows your topology, and neither tells you which service is the
source and which is a victim. Traya consumes the same telemetry and produces a ranked
conclusion with evidence.

**Do I have to replace my existing stack?**
No. Traya ingests standard OTLP and accepts Prometheus remote-write, so it runs
alongside what you have. Integration requires no Traya-specific code in your service.

**Why ClickHouse instead of separate stores for metrics, logs, and traces?**
Correlation across three query engines means three round trips and manual joins. One
analytical engine makes correlation a single query domain. The tradeoff accepted is
that ClickHouse is not transactional, which is why the control plane is Postgres.

**Is the confidence score a probability?**
No, and it is deliberately never presented as one. It is a heuristic derived from
candidate score and separation from the best rival hypothesis. The `rca_feedback`
corpus exists to make a calibrated model possible later.

**What happens when Traya is wrong?**
Every conclusion ships its evidence chain, its ranked alternatives, and its negative
evidence, so a wrong answer is inspectable rather than opaque. Tight races are
labelled *Competing* rather than resolved arbitrarily. Feedback is recorded per
incident.

**What if telemetry is missing or late?**
Correlation scores on the evidence present rather than dropping candidates, and
records unavailable sources in `degradedSources` so the UI can show that an analysis
was partial.

**Does ingest block my service if Traya is down?**
No. Sources export asynchronously; the gateway load-sheds and backpressures rather
than blocking, and returns 503 to the collector during a prolonged Kafka outage so
the collector retries and buffers. Nothing is acknowledged and then lost.

**Why is the intelligence tier a monolith?**
Incident volume is low — tens per day — while analysis depth is expensive, and depth
scales vertically. Its sub-modules sit behind interfaces so each is a future service
boundary, with a documented split point.

**Can I run only part of the stack?**
Yes. Ingest and query work without the intelligence tier; you get monitoring without
automated RCA, and queued incidents are analyzed when it returns.

**Is it production ready?**
It is `0.1.0-SNAPSHOT`. The pipeline, detection, correlation, RCA, and dashboard are
implemented and tested against real infrastructure with Testcontainers, and the chaos
suite verifies load shedding and replay without loss. Kubernetes and Terraform
substrate are not yet present.

---

## License

Licensed under the [Apache License 2.0](LICENSE).
