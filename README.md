<div align="center">

<img src="docs/images/logo.png" alt="Traya" width="220" />

# Traya

**Intelligent observability and incident intelligence for distributed systems.**

Traya ingests OpenTelemetry signals, detects incidents, reconstructs the failure
timeline, and produces evidence-backed root-cause hypotheses with an honest
confidence score.

[![CI](https://github.com/mithunveluru/traya/actions/workflows/ci.yml/badge.svg)](https://github.com/mithunveluru/traya/actions/workflows/ci.yml)
[![Integration](https://github.com/mithunveluru/traya/actions/workflows/integration.yml/badge.svg)](https://github.com/mithunveluru/traya/actions/workflows/integration.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange)](https://openjdk.org/projects/jdk/21/)

</div>

---

## Table of Contents

- [Why Traya](#why-traya)
- [Capabilities](#capabilities)
- [Architecture](#architecture)
- [The Dashboard](#the-dashboard)
- [Detection and Root Cause Analysis](#detection-and-root-cause-analysis)
- [Integrating Your Services](#integrating-your-services)
- [Getting Started](#getting-started)
- [API Overview](#api-overview)
- [Repository Structure](#repository-structure)
- [Technology Choices](#technology-choices)
- [Documentation](#documentation)
- [Contributing](#contributing)
- [Roadmap](#roadmap)
- [License](#license)

---

## Why Traya

Distributed systems are not short on data. They are short on answers. When
something degrades, an on-call engineer must answer six questions under time
pressure:

> What failed? When did it actually start? What changed? Which service is the
> source and which is a victim? What is the evidence? How confident am I?

Prometheus, Grafana, Loki, Tempo, and Jaeger can all *show* the data needed to
answer those questions. None of them *answer* them. They render; the human
correlates. Traya mechanizes that correlation for the common cases.

The aim, as an illustration and not a recorded result:

| Traditional monitoring says | Traya should say |
| --- | --- |
| "checkout latency is high" | "checkout latency is high **because** the `redis` calls it depends on are failing; checkout is the **victim**, redis is the **source**; the errors began before the symptom; CPU is normal, so this is not resource saturation; **confidence: High**" |

Three things make this possible:

1. **One store for all signals.** Metrics, logs, and traces live in a single
   analytical engine (ClickHouse), so correlation is one query domain instead of
   three tools joined by hand.
2. **Change events as first-class telemetry.** "What changed just before this
   broke" is the highest-value correlation input, and the one most stacks never
   ingest.
3. **Topology-aware blame direction.** A dependency graph inferred live from
   traces distinguishes a failing provider from a suffering consumer, so
   investigation starts at the cause instead of the loudest symptom.

The scarce resource Traya optimizes is **engineer time-to-understanding**, not
data volume.

---

## Capabilities

- **Vendor-neutral ingestion** — OTLP over gRPC (`:4317`) and HTTP (`:8085`),
  plus a Prometheus remote-write adapter. Sources authenticate per tenant and
  are never blocked: the gateway absorbs bursts and produces to Kafka at
  Kafka's pace.
- **Load shedding under overload** — the gateway sheds the lowest-value signal
  first rather than running out of memory. Measured with k6: 115,482 requests
  in 50 s, 62,029 shed with `429`, 53,453 accepted, `http_req_failed 0.00%`,
  gateway healthy afterward.
- **Replayable event backbone** — Kafka is the in-flight source of truth
  (`metrics.events`, `logs.events`, `traces.events`, `change.events`,
  `incidents.events`). Every derived store is rebuildable by replay; a
  ClickHouse outage mid-ingest pauses consumers with offsets uncommitted and
  replays on recovery with zero loss, verified by the chaos suite.
- **Automatic detection** — ordered rules with sustain windows, evaluated
  against robust statistics (median + MAD baselines). No ML in the critical
  path: on day one there are no labels, and unsupervised anomaly detection
  without a feedback loop relocates false positives rather than removing them.
- **Incident grouping** — one failure produces one incident, not forty alerts.
  Related breaches attach to the open incident and services get explicit
  `source` and `victim` roles.
- **Explainable RCA** — candidates are scored on time, topology, strength, and
  causal direction; the result ships ranked hypotheses, an evidence chain,
  negative evidence ("CPU normal — not resource-bound"), and a confidence
  label that admits when hypotheses are competing.
- **Timeline and replay** — every incident carries an event-sourced timeline
  and a replay endpoint returning aligned multi-signal frames, so the failure
  can be scrubbed as a shape instead of inferred from timestamps.
- **Raw exploration** — metrics, traces, and logs are directly queryable for
  the cases automation does not cover. A log line carrying a trace ID links to
  the trace; the metrics-to-traces-to-logs join is a click, not a tool switch.
- **Graceful degradation** — losing the intelligence tier degrades Traya to
  plain monitoring; queued incidents are analyzed on recovery. Analyses that
  ran with a source missing say so in `degradedSources`.

---

## Architecture

```mermaid
flowchart TB
    subgraph Sources["Instrumented services (any language)"]
        A1["FluxLimit"]
        A2["your service"]
    end

    OTC["OpenTelemetry SDK / Collector"]
    GW["telemetry-gateway<br/>auth, validate, normalize, load-shed"]
    K[("Kafka<br/>replayable event backbone")]
    SP["stream-processor<br/>ClickHouse writes, detector windows"]

    subgraph Storage["Storage"]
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
    DET --> IS --> COR --> RCA --> PG
    COR --> DEP
    COR -.reads.-> CH
    COR -.reads.-> RD
    COR -.reads.-> PG
    API --> CH
    API --> PG
    UI --> API
    API -. "WebSocket push" .-> UI
```

The pipeline, end to end:

```
Application
    ↓  OpenTelemetry SDK or agent, zero Traya-specific code
telemetry-gateway (OTLP gRPC :4317 / HTTP :8085, per-tenant token)
    ↓  validate → normalize → deterministic idempotency key
Kafka (partitioned, ordered per key, replayable)
    ↓
stream-processor (batch writes + rolling detector windows)
    ↓
ClickHouse + Redis
    ↓  robust z-score vs median/MAD baseline, rule sustained over FOR window
Detection → Incident grouping → Correlation → RCA ranking
    ↓
Postgres → REST + WebSocket → Dashboard
```

Design decisions worth knowing:

- **Idempotency everywhere.** At-least-once delivery is a given, so every
  signal gets a deterministic key; redelivery is a no-op via
  `ReplacingMergeTree` in ClickHouse and upserts in Postgres.
- **Traces stay whole.** Spans are keyed by `trace_id`, so a whole trace lands
  ordered on one partition — no cross-partition shuffle to assemble it.
- **Two stores, two jobs.** ClickHouse orders by
  `(tenant_id, service_name, name, ts)` so a series scan is contiguous and
  tenant isolation rides the sort key for free. Postgres holds incidents,
  evidence, and analyses, because conclusions need transactions.
- **Poison never blocks.** Unparseable records go to a dead-letter topic with
  the error attached; the stream keeps moving.
- **Intelligence is one deployable.** Correlation, RCA, and the graph are
  chatty and share an in-memory world model; incident volume is tens per day
  while analysis depth is expensive, which scales vertically. Its sub-modules
  sit behind interfaces (`DependencyGraph`, `CorrelationEngine`,
  `RootCauseRanker`), each a future service boundary.
- **Traya monitors itself** through Prometheus and Grafana on a separate path —
  a down system cannot be relied on to report itself down.

---

## The Dashboard

Conclusion-first: it never opens on a wall of raw graphs. Sign in by pasting
the output of `make token`; the tenant is derived server-side from the token.
Navigation is grouped by intent — **Monitor** (Overview, Incidents) is where
on-call lands, **Explore** (Services, Dependencies, Deployments, Metrics,
Traces, Logs) is the raw evidence underneath a conclusion.

### Overview

![Overview](docs/images/dashboard-overview.png)

Answers "is anything broken right now, and what changed?" in one screen.
Active incidents first, then service health, then recent changes — placed
side by side deliberately, because "we deployed" next to "it broke" is the
connection an engineer should make before opening anything.

### Incidents

![Incidents](docs/images/incidents.png)

The triage queue. Each row carries severity, status, affected services with
their roles, and the current top hypothesis, so triage rarely requires opening
the incident. Search spans title, service, and likely cause.

### Incident Detail

![Incident detail](docs/images/incident-detail.png)

One failure, completely: the conclusion with its confidence label, every
ranked candidate with evidence, the **Ruled out** panel (negative evidence,
shown as prominently as positive), the evidence graph, the timeline, and a
feedback control that records whether the call was right. Deep-linkable —
paste the URL into Slack and a colleague lands on the same view.

### Timeline Replay

![Timeline replay](docs/images/timeline-replay.png)

Scrub the incident window with every signal aligned on one time axis and
timeline events marked, so "the deploy landed, then the pool drained, then
latency moved" is visible as a shape instead of inferred from timestamps.

### Metrics Explorer

![Metrics explorer](docs/images/metrics-explorer.png)

Plot any ingested series — the detector's own input. When a rule fires, or
fails to, this is where you see why. One line per emitting service, a
crosshair that reads every series at the same instant, and an honest bucket
size on display.

The remaining Explore views follow the same pattern: **Dependencies** renders
the live inferred topology with health-colored edges, **Traces** searches by
service, status, or duration and renders span waterfalls, **Logs** searches
bodies in a window with trace links, **Deployments** is the full change log,
and **Settings** shows the exact weights and rules that produced your last
RCA, read live from the running engine.

---

## Detection and Root Cause Analysis

### Detection

Rules are ordered, first match wins, each requiring a robust z-score (against
a sliding baseline) in the harmful direction, sustained for a `FOR` window:

| Rule | Metric pattern | Worse | z | Sustain |
| --- | --- | --- | --- | --- |
| `request-drop` | `*duration*.count` and the count of any histogram | down | 6 | 60s |
| `latency-spike` | `*duration*` | up | 4 | 60s |
| `error-rate-spike` | `*error*` | up | 4 | 60s |
| `pool-left` | `*pool*` with `available` or `idle` as a word | down | 5 | 60s |
| `cpu-left` | `*cpu*` with `idle` as a word | down | 6 | 60s |
| `memory-left`, `disk-left` | the same word with `available` or `free` as a word | down | 6 | 60s |
| `saturation` | `*pool*` | up | 5 | 60s |
| `overload` | `*rate_limited*` | up | 4 | 60s |
| `traffic-drop` | `*.rate` | down | 6 | 60s |
| `cpu`, `memory`, `disk`, `sockets`, `queue` | the same word | up | 6 | 60s |
| `statistical-default` | `*` | either | 6 | 60s |

Counters are judged as rates and histograms as request rate and p95 latency, each
attribute set on its own. A baseline is the ten minutes before the
move, or up to thirty for slow series, and needs ten samples over at least five. Moves are judged
against the series' own spread, and never against less than 5% of its median.

The recorded **onset** is when the series actually broke from baseline, not
when the alert fired — correlation searches backward from there.

### Scoring

Candidates in the blast window — change events, anomalous metrics, errored
spans — are scored with four weighted terms. A failed call counts against the
service that was called, even one that sends no telemetry of its own:

```
score = w_t·Temporal(Δt) + w_g·Topological + w_s·Strength(z) + w_d·Directionality
        0.35              0.25              0.20              0.20
```

- **Temporal** — full credit just before onset, decaying over five minutes.
- **Topological** — blast-path membership: inside the dependency closure or
  not.
- **Strength** — normalized robust z-score.
- **Directionality** — causal direction. A failing **provider** scores 1.0, as
  does a **change on the symptom's own service** (a deploy is the most common
  self-inflicted outage). A co-symptom on the same service scores 0.35; a
  consumer scores 0.15.

Membership and direction are separate terms on purpose: an earlier version
graded topology by hop distance and double-counted proximity, letting a
knock-on anomaly on the victim outrank the dependency that actually broke.
The regression is pinned by
`CandidateScorerTest.providerFailureOutranksCoSymptomOnTheVictimService`.

Analysis also starts **from the victim**, not from whichever series breached
first — a failing provider's own metric often fires before the user-facing
symptom it causes, and starting there would invert the story. Pinned by
`RcaFlowIntegrationTest.incidentIsAnalyzedFromItsVictimEvenWhenTheProviderBreachedFirst`.

### Confidence

Ranking computes a **separation factor** — the gap between the top candidate
and the best candidate blaming a *different* service:

```
separation = 1 - (rival / top)
confidence = top × (0.55 + 0.45 × separation)
```

Labels: `High` (≥0.70), `Medium` (≥0.45), `Low`, or `Competing` when
separation falls under 0.15. The score is an honest heuristic and is never
presented as a probability — the `rca_feedback` table exists to build the
corpus that makes a calibrated model possible later.

---

### Measured accuracy

Traya is not accurate yet. These numbers come from recorded faults in the public
[RCAEval](https://github.com/phamquiluan/RCAEval) benchmark, replayed through
the real pipeline with `rca-1.0.0`:

- About 63 false alarms per hour of healthy telemetry
- Working alone, the right service ranks first in 121 of 362 cases (33%)
- Told the fault time, where traces give it a dependency graph, 41 of 59 (69%).
  Picking the service with the highest anomaly score gets 54 (92%)
- Told the fault time, without traces around the entry service, 6 of 289 (2%),
  because Traya can then only consider that one service. Highest anomaly score
  gets 186 (64%)

The faults were injected into demo systems; they are not production incidents.
Details, limits and how to rerun: [docs/progress.md](docs/progress.md). Raw
results: [docs/results](docs/results/rca-1.0.0-development/results.json).
`make eval` runs a six-case version.

## Integrating Your Services

Traya contains no project-specific logic. Any OpenTelemetry-instrumented
service integrates the same way, without touching Traya's source:

1. **Export OTLP to the gateway** —
   `http://<host>:8085/v1/{traces,metrics}` or gRPC `:4317`, with
   `Authorization: Bearer <ingest-token>`.
2. **Trace the failing hop as its own service** so Traya infers the
   `caller → provider` edge and can rank the provider as the source.
3. **Emit the user-facing symptom as a gauge** that spikes under fault — a 429
   rate, an upload latency, a queue depth.
4. **Emit a saturation metric that stays flat** — CPU or memory — so Traya can
   rule out the obvious wrong answer as negative evidence.
5. **Inject faults for 60–90 s** so they clear the detection sustain window.
6. **Assert the RCA** — poll until the analyzed incident's top hypothesis
   names the true source (`scripts/scenarios/lib.sh::assert_top_hypothesis`).

### The FluxLimit reference integration

FluxLimit is a Redis-backed distributed rate limiter configured to fail
closed. When its Redis slows down, the limiter converts store latency into a
user-visible 429 storm across every endpoint at once — the symptom appears
everywhere, the cause is one hop deep, and the store's own latency metric
often breaches *before* the storm it causes. It is a genuinely hard test of
causality direction.

Run it end to end:

```sh
make up
scripts/scenarios/fluxlimit-redis-slowdown.sh
```

The script fetches FluxLimit's public Spring Boot example at a pinned commit,
runs it unmodified under the stock OpenTelemetry Java agent, warms up healthy
traffic, pauses FluxLimit's dedicated Redis for ~110 s so commands exceed their
timeout, and exits non-zero if Traya's top hypothesis does not name Redis.

Traya has not passed it in this form yet. Earlier results came from hand-made
gauges in an unpublished copy of FluxLimit and are not repeated here. What the
agent really sends, and why the current engine is expected to miss it, is in
[docs/reference-integrations.md](docs/reference-integrations.md).

Two further integrations, FlowSight and ClearClause, are surveyed there too.

---

## Getting Started

### Prerequisites

| Requirement | Version |
| --- | --- |
| Java | 21 |
| Docker + Compose | current |
| Node | 22 |
| pnpm | 11.1.2 (pinned via `packageManager`) |

### Setup

```sh
git clone https://github.com/mithunveluru/traya && cd traya

make hooks    # commit-style and formatting git hooks
make secret   # generate the local JWT signing key into .env
make up       # kafka, schema-registry, clickhouse, postgres, redis, prometheus, grafana
make seed     # insert the local dev tenant
```

`make up` also creates Kafka topics, applies the ClickHouse DDL, and runs
Flyway migrations. `api-bff` and `intelligence` **refuse to start without
`TRAYA_AUTH_SECRET`** — there is no default key. Export the local one first:

```sh
set -a; . ./.env; set +a
```

| Variable | Purpose |
| --- | --- |
| `TRAYA_AUTH_SECRET` | JWT signing key shared by `api-bff` and `intelligence`, minimum 32 bytes |
| `TRAYA_INGEST_TOKENS` | ingest tokens as `token=tenant,...`; locally `local-dev-token` |
| `POSTGRES_*` / `CLICKHOUSE_*` | store credentials; compose defaults match `.env.example` |

### Run

Each service runs from Gradle in its own shell, with `.env` exported:

```sh
./gradlew :services:telemetry-gateway:bootRun    # :8085, OTLP gRPC :4317
./gradlew :services:stream-processor:bootRun     # :8082
./gradlew :services:intelligence:app:bootRun     # :8083
./gradlew :services:api-bff:bootRun              # :8084
pnpm --filter @traya/dashboard dev               # :5173
```

Open http://localhost:5173 and sign in with the output of `make token`.
Kafka, schema-registry, ClickHouse, Postgres, Redis, Prometheus, and Grafana
sit on `:9092`, `:8081`, `:8123`, `:5433`, `:6379`, `:9090`, and `:3000`.

### Try it

Send a metric:

```sh
curl -X POST http://localhost:8085/telemetry/metrics \
  -H 'Authorization: Bearer local-dev-token' \
  -H 'Content-Type: application/json' \
  -d "[{\"serviceName\":\"checkout\",\"name\":\"http.server.duration\",
       \"timestampUnixNano\":$(date +%s)000000000,\"value\":512.0}]"
```

`202 {"accepted":1,"shed":0}` confirms it reached Kafka. This JSON endpoint
exists for testing; OTLP is the real integration surface.

Record a deployment — the highest-value correlation input, and one that
belongs in your CI pipeline after every release:

```sh
curl -X POST http://localhost:8085/api/v1/events \
  -H 'Authorization: Bearer local-dev-token' -H 'Content-Type: application/json' \
  -d '{"service":"payment","event_type":"deploy","version":"2.3.1",
       "occurred_at":"2026-01-16T10:00:00Z","idempotency_key":"deploy:payment:2.3.1"}'
```

Incidents appear in the dashboard without refreshing — they are pushed over
WebSocket as they open, update, and complete analysis.

### Verify

```sh
make test     # unit + Testcontainers integration tests
make lint     # Spotless, Checkstyle, Prettier, ESLint
make build    # full Gradle build
make chaos    # gateway load-shed and store-outage injection
make down     # stop the stack
```

---

## API Overview

REST for query and command, WebSocket for live push. Everything is versioned
under `/api/v1` and **tenant-scoped from the auth token, never from the URL**.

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

Raw reads over ClickHouse. Every predicate is a bound parameter and every
query is prefixed by the tenant from the token. A ClickHouse outage degrades
these to empty results rather than failing the page.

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

Errors use one envelope everywhere, and the dashboard and BFF share a Pact
contract verified on both sides, so a breaking response change fails CI rather
than the browser:

```json
{
  "error": {
    "code": "INCIDENT_NOT_FOUND",
    "message": "No incident inc_9999 for tenant acme",
    "request_id": "req_..."
  }
}
```

---

## Repository Structure

A monorepo: services share the telemetry model, the Avro schemas, and CI, so
the contracts cannot desynchronize.

```
traya/
├── libs/
│   ├── telemetry-model/       canonical Signal, idempotency and partition keys
│   ├── schema/                Avro schemas, registry client, topic names
│   └── common-security/       tenant token resolution (JWT), test fixtures
├── services/
│   ├── telemetry-gateway/     OTLP + remote-write ingest, auth, load shedding
│   ├── stream-processor/      Kafka → ClickHouse batches, detector windows, DLQ
│   ├── intelligence/          detection, grouping, graph, correlation, rca
│   └── api-bff/               REST query fan-out, WebSocket push, auth
├── frontend/dashboard/        React + TypeScript dashboard
├── infrastructure/
│   ├── docker/                local compose stack, init scripts, Grafana
│   ├── migrations/            ClickHouse DDL, Flyway Postgres migrations
│   └── k6/                    gateway load profile
├── contracts/pacts/           dashboard ↔ api-bff consumer contract
├── scripts/                   chaos injection and end-to-end scenarios
└── docs/                      integration and chaos documentation
```

---

## Technology Choices

| Choice | Why | Tradeoff accepted |
| --- | --- | --- |
| **Java 21 + Spring Boot 3.4** | virtual threads make blocking query fan-out cheap; mature Kafka/JDBC/security ecosystem | baseline memory, framework weight |
| **WebFlux (gateway only)** | the ingest edge is I/O-bound fan-in; backpressure maps onto "absorb bursts, produce at Kafka's pace" | reactive debugging, so it is confined to one service |
| **Kafka + Avro + Schema Registry** | partitioned, replayable, ordered per key; additive-only schema evolution enforced in CI | operationally heavy |
| **ClickHouse** | one analytical engine for all three signals makes correlation a single query domain | not transactional — hence Postgres for the control plane |
| **PostgreSQL** | incidents, evidence, and analyses need transactions and read-your-writes | none serious for this role |
| **Redis** | sub-millisecond detector windows | not durable, which is fine — all of it derives from Kafka |
| **React 18 + TypeScript + Vite** | typed contract against the BFF, shared with the Pact test | — |
| **Testcontainers + Pact + k6** | integration tests run against real Kafka/ClickHouse/Postgres/Redis; contracts verified on both sides; load claims measured | slower CI than mocks |

---

## Documentation

| Document | Contents |
| --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | the authoritative design: components, data, API, reliability, security, ADRs |
| [docs/reference-integrations.md](docs/reference-integrations.md) | the integration pattern and per-service scenarios |
| [docs/chaos-suite.md](docs/chaos-suite.md) | failure coverage map and observed results |

---

## Contributing

Contributions are welcome. The bar is a production codebase, not a demo.

1. Open an issue describing the problem before writing code; design changes
   need an ADR against `ARCHITECTURE.md`.
2. Branch from `main` and run `make hooks` once — commit-message and
   formatting hooks are enforced. Subjects are imperative, lowercase, at most
   seven words.
3. A change is done when it has tests (unit for logic, Testcontainers for
   integration), updated documentation, exposed metrics, errors surfaced
   through the standard envelope, and a green `make up` + CI run. Changes to
   intelligence must keep the golden-incident regression test passing.

Comments are exceptional, not expected — write one only when it carries
information the code cannot. Formatting is enforced by Spotless, Checkstyle,
Prettier, and ESLint, so it is never a review topic.

---

## Roadmap

Ordered by when the prerequisites exist, not by preference.

- **Kubernetes and Terraform substrate** for the four-deployable topology
  already built as container images.
- **Additional reference integrations** — FlowSight and ClearClause are
  surveyed and documented; implementing them proves genericity beyond a single
  producer.
- **Learned RCA ranking** — replace the heuristic weights with a model trained
  on `rca_feedback`; only then does confidence become a calibrated
  probability.
- **ML anomaly detection** — per-metric forecasting once the feedback loop has
  produced labels, not before.
- **Remediation suggestions** — "Roll back v2.3.1?" behind approval, and later
  guarded automation for well-understood failure classes.
- **Multi-tenancy hardening and scale** — isolation tiers, quotas, tiered
  storage, a dedicated graph store if the dependency graph outgrows one
  process.

---

## License

Licensed under the [Apache License 2.0](LICENSE).
