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

| Traditional monitoring says | Traya says |
| --- | --- |
| "checkout latency is high" | "checkout latency is high **because** the `redis` hop it depends on is returning errored spans; checkout is the **victim**, redis is the **source**; evidence: 637 error spans in `EVAL`, onset 1.4 min before the symptom; CPU normal (z=-1.4), so this is not resource saturation; **confidence: High (0.87)**" |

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
- **Incident workflow, not just detection** — an incident can be acknowledged,
  assigned, annotated, resolved and reopened, and every transition is one
  transaction that writes the state, the timeline entry and its outbound event
  together. Nothing is announced that did not commit.
- **Notification that respects the premise** — one failure produces one
  incident, and one incident produces one notification per *lifecycle
  transition*. Signal attachment, the firehose Traya exists to collapse, never
  pages anyone. Delivery is a signed webhook with bounded exponential backoff,
  a stable delivery id for receiver-side dedup, and a queryable ledger saying
  why anything did or did not arrive. Maintenance windows silence the
  notification, never the detection.
- **Postmortems that write themselves** — timeline, evidence, ranked
  hypotheses, the deploys in the hour before onset, responder notes and the
  recorded verdict, assembled into Markdown with no manual input.
- **Replica-safe intelligence** — the tier runs more than one instance without
  detecting anything twice. Kafka consumers partition their own work; the
  scheduled detector is owned by exactly one replica at a time through a
  Postgres advisory lock, so there is no lease clock to tune and no
  split-brain to reason about. Detector state lives in Redis, so a
  half-finished sustain window is finished by whichever replica is promoted
  rather than lost with the process.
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
- **One deployable, still several replicas.** Vertical-first is about where
  analysis depth scales, not about running a single process. Consumers
  partition by Kafka group; scheduled work is single-owner by advisory lock;
  detector state is in Redis. Every replica replays `traces.events` into its
  own copy of the graph, so a promoted follower already holds the world model
  and does not warm up.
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

It is also where the incident gets *worked*. **Acknowledge** takes it (the
list marks everything else `unacked`, so nothing sits unclaimed), **Assign**
names an owner, **Notes** records what you found — they end up in the
postmortem — and **Resolve** / **Reopen** close and reopen the call. **Who was
told** is the delivery ledger: which notifications fired, how many attempts
they took, and the last error if one is still retrying, so a silent endpoint
is visible rather than assumed. A fourth tab renders the generated
**Postmortem** as Markdown with copy and download, because that document's job
is to leave Traya intact.

> The screenshots above predate the responder controls and the Postmortem tab.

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
RCA, read live from the running engine, alongside the notification endpoints
(admin) and maintenance windows that decide who gets told.

---

## Detection and Root Cause Analysis

### Detection

Rules are ordered, first match wins, each requiring a robust z-score (against
a sliding median + MAD baseline) sustained for a `FOR` window:

| Rule | Metric pattern | z | Sustain |
| --- | --- | --- | --- |
| `latency-spike` | `*duration*` | 4 | 60s |
| `error-rate-spike` | `*error*` | 4 | 60s |
| `saturation` | `*pool*` | 5 | 60s |
| `overload` | `*rate_limited*` | 4 | 60s |
| `statistical-default` | `*` | 6 | 90s |

The recorded **onset** is when the series actually broke from baseline, not
when the alert fired — correlation searches backward from there.

### Scoring

Candidates in the blast window — change events, anomalous metrics, errored
spans — are scored with four weighted terms:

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

The script warms up healthy traffic, pauses FluxLimit's dedicated Redis for
~110 s so commands exceed their timeout, and asserts Traya's verdict. Observed
result from a real run:

```
incident      inc_…  status=analyzed  severity=high
symptom       fluxlimit                          (victim, analysed from here)
source        redis                              (provider)

top hypothesis
  637 error spans in redis 'EVAL'                score 0.873   Confidence: High

ranked candidates
  637 error spans in redis 'EVAL'                0.873
  fluxlimit.requests z=-100                      0.779   (co-symptom on the victim)

ruled out
  process.cpu.utilization normal (z=-1.4) on fluxlimit — not resource-bound
```

The script exits non-zero if the top hypothesis does not name Redis, so this
is a test, not a demo. It runs weekly in CI. Two further integrations
(FlowSight, ClearClause) are surveyed in
[docs/reference-integrations.md](docs/reference-integrations.md).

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

Intelligence tunables have working defaults and only need setting to run more
than one replica differently from the rest:

| Property | Default | Purpose |
| --- | --- | --- |
| `traya.scheduler.lock-key` | `774127` | advisory-lock key electing the scheduler owner; every replica of one deployment must share it, and two deployments against one Postgres must not |
| `traya.scheduler.lease-interval-ms` | `5000` | how often a follower attempts promotion — the upper bound on failover time |
| `traya.scheduler.socket-timeout-ms` | `10000` | when a black-holed lock session is treated as lost |
| `traya.detection.state-ttl-ms` | `7200000` | idle expiry on per-series detector state in Redis |
| `traya.outbox.relay-interval-ms` | `1000` | how often the outbox drains to Kafka and notification planning |
| `traya.webhook.max-attempts` | `8` | attempts before a delivery is abandoned as `dead` |
| `traya.webhook.backoff-base-ms` / `-max-ms` | `5000` / `600000` | exponential backoff floor and cap, jittered |
| `traya.webhook.timeout-ms` | `10000` | per-attempt connect and request timeout |
| `traya.dashboard.base-url` | `http://localhost:5173` | root for the deep link in every webhook payload |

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

Then produce a real incident with the FluxLimit scenario above and watch it
appear in the dashboard without refreshing — incidents are pushed over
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
| `POST` | `/api/v1/incidents/{id}/ack` | acknowledge; idempotent, notifies once |
| `POST` | `/api/v1/incidents/{id}/assign` | assign a responder |
| `GET`/`POST` | `/api/v1/incidents/{id}/annotations` | investigation notes on the timeline |
| `POST` | `/api/v1/incidents/{id}/resolve` | close by hand |
| `POST` | `/api/v1/incidents/{id}/reopen` | reopen a call that was wrong |
| `GET` | `/api/v1/incidents/{id}/postmortem` | generated postmortem, `text/markdown` |
| `GET` | `/api/v1/services` | discovered services with rolling health |
| `GET` | `/api/v1/services/{id}/health` | health detail and key signals |
| `GET` | `/api/v1/changes` | change log, filterable by service and type |
| `GET` | `/api/v1/dependencies` | dependency graph nodes and edges |
| `GET` | `/api/v1/settings` | live engine version, scoring weights, detection rules |
| `GET`/`PUT` | `/api/v1/services/{name}/owner` | service ownership (admin to set) |
| `GET`/`POST`/`DELETE` | `/api/v1/webhooks` | notification endpoints (admin) |
| `GET`/`POST`/`DELETE` | `/api/v1/suppressions` | maintenance windows |
| `GET` | `/api/v1/deliveries` | delivery ledger — status, attempts, last error |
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

### Webhook delivery

Every notifiable transition POSTs one JSON body per configured endpoint:

```
X-Traya-Delivery: dlv_a1b2c3…      stable across retries — deduplicate on it
X-Traya-Event:    OPENED            OPENED · ANALYZED · ACKNOWLEDGED · RESOLVED · REOPENED
X-Traya-Incident: inc_8842
X-Traya-Signature: sha256=…         HMAC-SHA256 of the body, when a secret is set
```

```json
{
  "event": "OPENED",
  "occurred_at": "2026-01-16T10:04:00Z",
  "incident": {
    "id": "inc_8842", "severity": "high", "status": "open",
    "url": "https://traya.example.com/incidents/inc_8842",
    "affected_services": [
      {"name": "checkout", "role": "victim", "owner": "team-checkout", "contact": "#checkout"}
    ],
    "top_hypothesis": "637 error spans in redis 'EVAL'",
    "confidence": 0.873, "confidence_label": "High"
  },
  "detail": {"actor": "ada"}
}
```

The payload is rendered once, at planning time, and stored on the delivery
row — a retry three minutes later resends what the transition said, not what
the incident has since become.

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
