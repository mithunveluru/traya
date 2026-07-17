# Pulse — Implementation Plan

**6-Week Executable Roadmap** · Status: `Active` · Executable by one strong engineer

> Derived from `ARCHITECTURE.md` (the source of truth). This plan does **not** redesign anything — it sequences the build. Every week ships a working vertical slice, not a layer of scaffolding with no payoff. Timeboxes assume one focused senior engineer; they are targets, not contracts.

---

## Development Strategy

- **Build vertical slices, not horizontal layers.** The goal each week is a thing that *works end-to-end*, however narrow. Week 2 isn't "the gateway" — it's "a metric leaves a service and lands queryable in ClickHouse." A working thin slice beats three half-built layers every time.
- **Foundations first, in dependency order.** Kafka + schemas + `telemetry-model` before anything that produces or consumes events. You cannot test ingestion without the store; you cannot test correlation without ingestion. Build in that order (see **Coding Order**).
- **Avoid premature abstractions.** Write the concrete correlation scorer before the pluggable scoring framework. The interfaces that matter are already named in `ARCHITECTURE.md` (`DependencyGraph`, `CorrelationEngine`, `RootCauseRanker`); everything else stays concrete until a second implementation actually exists.
- **Production-first mindset.** Every service ships with config, structured logging, health endpoints, metrics, and error handling from its first commit — not bolted on in Week 6. "Make it work" and "make it observable" are the same commit.
- **Test continuously.** Testcontainers integration tests run in CI from Week 1. The golden-incident regression test (recorded telemetry → expected RCA) is added the moment RCA exists and guards every later change.
- **Dogfood.** Pulse monitors Pulse (meta-observability) from Week 1 — the fastest way to find ingestion bugs is to be your own first noisy tenant.

---

## Phase 0 — Project Foundation

**Duration:** Days 1–2

**Tasks**
- Initialize the monorepo with the `ARCHITECTURE.md §5` structure (`libs/`, `services/`, `frontend/`, `infrastructure/`, `contracts/`, `docs/`).
- Gradle multi-module build (Java 21 toolchain) for backend; pnpm workspace for frontend.
- `docker-compose.yml` with the full local stack scaffolded (Kafka KRaft, ClickHouse, Postgres, Redis, schema-registry) — services can be empty stubs initially.
- CI pipeline (GitHub Actions): build → unit test → integration test (Testcontainers) → lint → container image build.
- Code-quality tooling: Spotless/Checkstyle (Java), ESLint/Prettier (TS), pre-commit hooks, Conventional Commits, PR template.
- `.env.example`, Makefile targets (`make up`, `make test`, `make seed`).

**Deliverable:** `make up` brings the infra online; `make test` runs green on an empty skeleton; CI passes on the first PR.

---

## Week 1 — Core Platform Foundation

**Goal:** the Pulse skeleton — every service boots, is configured, logs, exposes health, and the full infra is running locally.

**Backend**
- Four Spring Boot 3 service skeletons (`telemetry-gateway`, `stream-processor`, `intelligence`, `api-bff`) that boot and register.
- Centralized configuration (Spring Config / env-driven, 12-factor), profiles for `local`/`prod`.
- Structured JSON logging with trace context fields; correlation/request IDs.
- `/health` (liveness) + `/ready` (readiness) on every service; `/metrics` (Micrometer→Prometheus) for meta-observability.
- `libs/telemetry-model` (canonical `Signal`, idempotency-key logic) and `libs/schema` (Avro definitions + registry client) as the first real code — everything depends on these.

**Infrastructure**
- `docker-compose` finalized: Kafka + ClickHouse + Postgres + Redis + schema-registry, **plus Prometheus + Grafana for meta-observability** (monitoring Pulse itself, per ADR-8). Loki/Tempo optional and off by default.
- Kafka topics created by an init job (`metrics.events`, `logs.events`, `traces.events`, `change.events`, `incidents.events`, `pulse.dlq.*`) with the `ARCHITECTURE.md §3.2` partition/retention config.
- Postgres migrations (Flyway) for the control-plane schema; ClickHouse migrations for telemetry tables.

**Deliverable:** all infra runs locally; every service boots green, exposes health + metrics, and its own telemetry appears in Prometheus/Grafana.

---

## Week 2 — Telemetry Pipeline

**Goal:** applications can send telemetry into Pulse and it lands queryable.

**OpenTelemetry integration**
- Gateway exposes an **OTLP/gRPC + HTTP** receiver (the real integration surface) and, for convenience/testing, thin HTTP endpoints:
  `POST /telemetry/metrics`, `POST /telemetry/logs`, `POST /telemetry/traces`.
- Prometheus remote-write adapter endpoint (legacy path).

**Telemetry Gateway**
- Auth (tenant token/mTLS), schema validation against `libs/schema`, normalization to canonical `Signal`, deterministic idempotency-key assignment.
- WebFlux reactive pipeline with **backpressure** and **load-shedding** (drop lowest-value signal under pressure).
- Kafka producer (idempotent) to `metrics.events` / `logs.events` / `traces.events` keyed per `ARCHITECTURE.md §3.2`.

**Stream processor**
- Consumers for each topic → **batched** ClickHouse writes; trace assembly (spans keyed by `trace_id`); detector-window maintenance in Redis (median+MAD baselines).
- DLQ routing for poison records; circuit breaker around ClickHouse.

**Cross-cutting**
- Avro serialization + schema-registry compatibility check wired into CI.
- Error handling: retries w/ backoff, DLQ, idempotent replay verified by a test that double-delivers a batch.

**Deliverable:** a demo service (or the load-generator) emits OTel telemetry → it's queryable in ClickHouse within seconds; re-delivery produces no duplicates.

---

## Week 3 — Processing Layer

**Goal:** Pulse understands relationships between services.

**Correlation Engine (foundations)**
- Blast-window reads from ClickHouse + Redis; event grouping; evidence-object creation (typed: `change|metric|trace|infra|negative`).
- Correlation windows (lookback/settle) from `ARCHITECTURE.md §3.3`; the concrete scoring function (temporal + topological + strength + directionality). No pluggable framework yet — just the working scorer behind the `CorrelationEngine` interface.

**Dependency Engine**
- Trace processing → `caller→callee` edge extraction; weighted, decaying service graph; in-memory adjacency + reverse index; snapshot to Postgres `service_edges`.
- Per-node/edge health scoring feeding the directionality term.

**Persistence**
- Service registry (auto-discovered from telemetry `service.name`); change-event storage (`POST /api/v1/events` → `change.events` → Postgres); dependency-graph snapshot + history.

**Deliverable:** feeding traces produces a live dependency graph queryable via `GET /api/v1/dependencies`; a synthetic latency spike yields a scored candidate list with evidence (not yet a full incident/RCA — that's Week 4).

---

## Week 4 — Incident Intelligence

**Goal:** Pulse automatically detects and explains failures.

**Incident Engine**
- Rule-based detection: YAML rule schema + evaluator against Redis windows, with `FOR` sustain clauses (kills single-spike noise). Ship the `ARCHITECTURE.md §3.4` starter rules (error-rate+latency, saturation).
- Statistical detection: robust z-score (median+MAD), EWMA trend, hourly seasonality guard.
- Incident lifecycle state machine (Watching→Suspected→Open→Correlating→Analyzed→Resolved); severity from magnitude × blast radius; **grouping/de-dup** (attach signals to open incidents; collapse correlated cross-service incidents into one).

**RCA Engine**
- Evidence aggregation → candidate scoring → normalized ranking with the **separation factor**; confidence as an **honest heuristic** (framed "High (0.92)", never "92% probability").
- Evidence DAG persisted (`analysis_results` + `evidence`) with `engine_version`; explainability payload for the UI.
- `rca_feedback` capture endpoint wired (calibration corpus starts filling now).

**Example output** (persisted + served via API):
```
Root Cause: payment-service DB connection pool exhaustion (deploy v2.3.1)
Evidence:
  • deploy v2.3.1 occurred 2 min before onset      (change,  0.35)
  • db.pool.pending z=+7 from 10:01                 (metric,  0.28)
  • db.client.duration z=+5                         (metric,  0.17)
  • errors localized to payment→db span             (trace,   0.12)
  • checkout CPU normal (z=0.3) — not resource-bound (negative)
Confidence: High (0.92)
```

**Deliverable:** injecting the checkout/payment scenario produces a correct, ranked, evidence-backed RCA end-to-end, retrievable via `GET /api/v1/incidents/{id}`. **Add the golden-incident regression test now.**

---

## Week 5 — Dashboard

**Goal:** the engineer-facing investigation experience.

**React dashboard** (TS + Tailwind), five pages:
1. **System Overview** — service health tiles, open-incident banner, throughput/error sparklines. Triage-first: red dominates, healthy is calm.
2. **Service Dependency Graph** (React Flow) — live topology colored by health; click-through to service signals/incidents; blast-radius highlight during incidents.
3. **Incident Details** — hero page: hypothesis + confidence + source/victim roles; **evidence graph** (React Flow, negative evidence greyed); timeline strip.
4. **Root Cause Analysis** — ranked candidates (#1/#2/#3) with separation ("high confidence" vs "competing hypotheses"); feedback buttons → `rca_feedback`.
5. **Timeline Replay** (D3) — synchronized multi-lane scrubber with play + event markers; consumes `GET /incidents/{id}/replay`.

**Cross-cutting**
- api-bff query endpoints wired to real ClickHouse/Postgres; WebSocket live-incident push.
- Dark-mode default, deep-linkable incident URLs, keyboard nav.
- Consumer-driven contract tests (Pact) between dashboard ↔ api-bff.

**Deliverable:** an engineer can open the dashboard, see the Week-4 incident, read its RCA, inspect the evidence graph, and scrub the replay — the full investigation loop.

---

## Week 6 — Integration and Hardening

**Goal:** a production-style demonstration across the three real services, plus resilience proof.

**FluxLimit** (Java/Redis) — add Micrometer→OTLP export, Redis telemetry (`redis.command.duration`, pool), rate-limit decision events on `change.events`; overload rule (`rate(429)↑ AND redis latency z>4`).
> **Scenario:** Redis slowdown → token buckets don't replenish → 429 spike. Pulse ranks **Redis latency (upstream, temporally leading)** as source; 429s are the victim symptom.

**FlowSight** (Java/OCR/async) — trace the OCR pipeline stages (`ocr.enqueue→process→analytics`), `trace_id` through async handoff; queue depth/lag + worker health; DB pool metrics.
> **Scenario:** OCR worker crash-loops → queue depth grows → receipt latency ↑. Pulse localizes to the OCR stage span (not DB/API); timeline shows worker crash before backup.

**ClearClause** (Python/Celery/Qdrant) — OTel Celery+FastAPI auto-instrumentation, per-queue lag, `embedding.duration`, `qdrant.search.duration`; trace the RAG chain.
> **Scenario:** Qdrant latency ↑ → Celery RAG tasks slow → queue backlog. Pulse ranks **Qdrant** as source; negative evidence (worker CPU/mem normal) rules out starvation.

**Testing**
- Unit (scoring, stats, change-point, rule eval — property-based where math), integration (Testcontainers end-to-end), contract (Pact + schema-registry), load (k6/Gatling on the gateway; verify load-shedding engages gracefully).
- **Chaos / failure simulations — double duty (survive + correctly diagnose):**
  - Redis slowdown (toxiproxy) → Pulse stays up **and** produces the FluxLimit RCA.
  - Database outage / pool exhaustion → consumers pause+replay, no loss **and** correct source/victim RCA.
  - Service crash (kill pod) → graph decays edge, incident opens, restart in timeline.
  - Latency injection on one hop → correlation localizes to *that* hop via traces.

**Deliverable:** a scripted end-to-end demo: trigger each scenario, watch Pulse detect → correlate → explain → replay, with the chaos suite proving both resilience and diagnostic accuracy.

---

## GitHub Issue Breakdown

Grouped by milestone. Labels: `type:*` (feature/infra/test/docs), `area:*` (gateway/streaming/intelligence/frontend/infra), `priority:*`. Substantial engineering tasks only — no busywork issues.

### Milestone: Phase 0 — Foundation

**#1 — Monorepo scaffold, build tooling, and CI pipeline**
*Description:* Stand up the repository structure, multi-module builds, and a green CI pipeline so all later work has a home and a safety net.
*Implementation Tasks:* create `ARCHITECTURE.md §5` tree; Gradle Java-21 multi-module + pnpm workspace; GitHub Actions (build→unit→integration→lint→image); Spotless/Checkstyle/ESLint/Prettier + pre-commit; PR template + Conventional Commits; Makefile (`up`/`test`/`seed`).
*Acceptance Criteria:* fresh clone → `make up` starts infra; `make test` green; CI passes on a PR; lint blocks a badly-formatted PR.
*Dependencies:* none. *Labels:* `type:infra`, `area:infra`, `priority:P0`. *Milestone:* Phase 0.

**#2 — Local infrastructure stack via Docker Compose**
*Description:* One-command local stack (Kafka, ClickHouse, Postgres, Redis, schema-registry, Prometheus, Grafana).
*Implementation Tasks:* compose file with health-checked services; Kafka KRaft; topic-init job with partition/retention config; Flyway (Postgres) + ClickHouse migration runner; Grafana provisioned with a Pulse-self dashboard.
*Acceptance Criteria:* all containers healthy; topics exist with correct config; migrations apply idempotently; Grafana shows Pulse service metrics.
*Dependencies:* #1. *Labels:* `type:infra`, `area:infra`, `priority:P0`. *Milestone:* Phase 0.

### Milestone: Week 1 — Platform Foundation

**#3 — Shared libraries: telemetry-model + schema**
*Description:* The spine every service depends on — canonical `Signal`, idempotency keys, Avro schemas + registry client.
*Implementation Tasks:* `Signal` type + normalization; deterministic idempotency-key function + tests; Avro schemas for all topics; registry client with compatibility-check integration; publish as internal Gradle modules.
*Acceptance Criteria:* schemas registered in local registry; a backward-incompatible change fails CI; idempotency key is stable across re-serialization (property test).
*Dependencies:* #1, #2. *Labels:* `type:feature`, `area:streaming`, `priority:P0`. *Milestone:* Week 1.

**#4 — Service skeletons with config, logging, health, metrics**
*Description:* Four bootable Spring Boot services with production hygiene from commit one.
*Implementation Tasks:* skeletons for gateway/stream-processor/intelligence/api-bff; 12-factor config + profiles; structured JSON logging w/ trace context; `/health`+`/ready`; Micrometer `/metrics` → Prometheus.
*Acceptance Criteria:* each service boots green; health/ready reflect dependency status; metrics scraped by Prometheus; logs are structured + correlatable.
*Dependencies:* #3. *Labels:* `type:feature`, `area:*`, `priority:P0`. *Milestone:* Week 1.

### Milestone: Week 2 — Telemetry Pipeline

**#5 — Telemetry Gateway: OTLP ingest, validate, normalize, produce**
*Description:* The ingestion surface — OTLP receiver + auth + normalization + Kafka production with backpressure/load-shedding.
*Implementation Tasks:* OTLP gRPC/HTTP receiver + thin HTTP test endpoints; tenant auth; schema validation; idempotency-key assignment; WebFlux backpressure + load-shedding; idempotent Kafka producer w/ correct keys; Prometheus remote-write adapter.
*Acceptance Criteria:* OTel SDK can export to the gateway; invalid payloads rejected with the standard error envelope; under synthetic overload the gateway sheds instead of OOMing (load test); messages land on correct partitions.
*Dependencies:* #3, #4. *Labels:* `type:feature`, `area:gateway`, `priority:P0`. *Milestone:* Week 2.

**#6 — Stream processor: ClickHouse writes, trace assembly, detector windows**
*Description:* Consume topics → durable telemetry + hot detector state, idempotently.
*Implementation Tasks:* consumers per topic; batched ClickHouse writes (`ReplacingMergeTree`); trace assembly by `trace_id`; Redis median+MAD window maintenance; DLQ routing; circuit breaker on ClickHouse; double-delivery dedup test.
*Acceptance Criteria:* telemetry queryable in ClickHouse within seconds; re-delivered batch produces no duplicates; poison record lands in DLQ without stalling the consumer; ClickHouse outage → consumer pauses + replays on recovery.
*Dependencies:* #5. *Labels:* `type:feature`, `area:streaming`, `priority:P0`. *Milestone:* Week 2.

### Milestone: Week 3 — Processing Layer

**#7 — Dependency Graph Engine from traces**
*Description:* Infer + maintain the live service dependency graph with health scoring.
*Implementation Tasks:* edge extraction from assembled traces; weighted decaying graph (in-memory + reverse index) behind `DependencyGraph` interface; Postgres `service_edges` snapshot; per-node/edge health; `GET /api/v1/dependencies`.
*Acceptance Criteria:* feeding traces yields correct edges; stale edges decay; graph rebuildable from `traces.events`; health scores update with error/latency.
*Dependencies:* #6. *Labels:* `type:feature`, `area:intelligence`, `priority:P0`. *Milestone:* Week 3.

**#8 — Correlation Engine: candidate generation + scoring + evidence**
*Description:* The core intelligence — turn a symptom into scored, evidence-backed candidates.
*Implementation Tasks:* blast-window reads (ClickHouse+Redis); candidate generation (changes/metrics/traces/infra); the four-term scorer; evidence objects incl. **negative evidence**; adaptive windows; behind `CorrelationEngine` interface.
*Acceptance Criteria:* synthetic latency spike yields a ranked candidate list; upstream cause outranks downstream victim; CPU-normal appears as negative evidence; deterministic given fixed input (unit test).
*Dependencies:* #7. *Labels:* `type:feature`, `area:intelligence`, `priority:P0`. *Milestone:* Week 3.

**#9 — Change-event ingestion + service registry**
*Description:* Make "what changed" a first-class correlation input.
*Implementation Tasks:* `POST /api/v1/events` → `change.events` → Postgres; deploy-webhook example; auto service-registry from telemetry; time-indexed change lookup for correlation.
*Acceptance Criteria:* a posted deploy event is retrievable and surfaces as a correlation candidate within the window; duplicate events dedup on idempotency key.
*Dependencies:* #6. *Labels:* `type:feature`, `area:intelligence`, `priority:P1`. *Milestone:* Week 3.

### Milestone: Week 4 — Incident Intelligence

**#10 — Incident Engine: detection, lifecycle, grouping**
*Description:* Decide "this is an incident," manage its lifecycle, and prevent alert storms.
*Implementation Tasks:* YAML rule schema + evaluator w/ `FOR` clauses; robust-stat detectors (z/EWMA/seasonality); lifecycle state machine; severity (magnitude×blast-radius); grouping/de-dup + source/victim roles.
*Acceptance Criteria:* starter rules fire on the scenario and *don't* fire on a single spike; correlated cross-service signals collapse into one incident; severity reflects blast radius.
*Dependencies:* #8, #9. *Labels:* `type:feature`, `area:intelligence`, `priority:P0`. *Milestone:* Week 4.

**#11 — RCA Engine: ranking, confidence, explainability + golden test**
*Description:* Produce the human-facing conclusion with receipts, and lock it with a regression test.
*Implementation Tasks:* evidence aggregation → normalized ranking + separation factor; heuristic confidence; persist evidence DAG (`analysis_results`+`evidence`, `engine_version`); `rca_feedback` endpoint; **golden-incident regression test** (recorded telemetry → expected RCA).
*Acceptance Criteria:* checkout/payment scenario → correct #1 hypothesis with evidence + confidence via API; tight race reported as "competing hypotheses"; golden test guards the scorer.
*Dependencies:* #10. *Labels:* `type:feature`, `area:intelligence`, `priority:P0`. *Milestone:* Week 4.

### Milestone: Week 5 — Dashboard

**#12 — api-bff query surface + WebSocket live push**
*Description:* Serve the dashboard: query fan-out + live incident stream.
*Implementation Tasks:* incident/service/dependency/timeline/replay endpoints over ClickHouse+Postgres; WebSocket `/stream/incidents`; auth + tenant scoping from token; Pact contracts.
*Acceptance Criteria:* all `ARCHITECTURE.md §7` endpoints return correct shapes; a new incident pushes over WebSocket; cross-tenant read is denied.
*Dependencies:* #11. *Labels:* `type:feature`, `area:gateway`, `priority:P0`. *Milestone:* Week 5.

**#13 — Dashboard: five investigation pages**
*Description:* The full engineer-facing investigation loop, conclusion-first.
*Implementation Tasks:* Overview tiles; React-Flow dependency graph; Incident Details + evidence graph; RCA page + feedback; D3 timeline replay; dark-mode, deep-links, live updates.
*Acceptance Criteria:* an engineer can find the Week-4 incident, read RCA, inspect evidence graph, and scrub the replay; feedback posts to `rca_feedback`; pages are deep-linkable.
*Dependencies:* #12. *Labels:* `type:feature`, `area:frontend`, `priority:P0`. *Milestone:* Week 5.

### Milestone: Week 6 — Integration & Hardening

**#14 — Reference integrations: FluxLimit, FlowSight, ClearClause**
*Description:* Prove genericity by wiring three real, different-shaped services and their signature incidents.
*Implementation Tasks:* per `Week 6` — Micrometer/OTel export, domain metrics, traces, and one reproducible failure scenario each.
*Acceptance Criteria:* each scenario reproducibly produces the expected RCA with correct source/victim; no Pulse code is service-specific.
*Dependencies:* #13. *Labels:* `type:feature`, `area:intelligence`, `priority:P1`. *Milestone:* Week 6.

**#15 — Test hardening: load + chaos suite**
*Description:* Prove Pulse survives *and* correctly diagnoses the failures it claims to.
*Implementation Tasks:* k6 load w/ load-shedding assertion; toxiproxy Redis slowdown; DB outage; pod kill; hop latency injection — each asserting survival + correct RCA.
*Acceptance Criteria:* full chaos suite passes in CI (or a scheduled job); each scenario yields the documented diagnosis; no data loss under store outages.
*Dependencies:* #14. *Labels:* `type:test`, `area:intelligence`, `priority:P0`. *Milestone:* Week 6.

---

## Coding Order

The exact sequence, and why each step must precede the next:

1. **Repository + CI (#1)** — nothing exists to test without a build and a pipeline. Everything lands here.
2. **Infrastructure stack (#2)** — you cannot integration-test ingestion or storage without real Kafka/ClickHouse/Postgres/Redis. Testcontainers reuses this exact config.
3. **Shared libraries — `telemetry-model` + `schema` (#3)** — the `Signal` type and Avro schemas are the contract every producer and consumer compiles against. Building a producer before the schema means rewriting the producer.
4. **Service skeletons (#4)** — config/logging/health/metrics established once, inherited by all. Retrofitting observability later touches every service.
5. **Telemetry Gateway (#5)** — the entry point; until data can enter, nothing downstream can be exercised with real input.
6. **Event pipeline + storage (#6)** — consumers + ClickHouse writes; now data is *durable and queryable*, the precondition for all analysis.
7. **Dependency graph (#7)** — correlation's directionality term needs the graph; build the graph before the thing that reads it.
8. **Correlation + change events (#8, #9)** — scoring needs both stored telemetry and the change log. This is the first "intelligent" output.
9. **Incident + RCA (#10, #11)** — detection triggers correlation; RCA ranks its output. Build detection→correlation→ranking in causal order.
10. **api-bff + Dashboard (#12, #13)** — the UI reads finished analysis. **Building UI before the backend produces real incidents means building against mocks and reworking it** — explicitly forbidden by the constraints.
11. **Integrations + hardening (#14, #15)** — real sources and chaos come last, once the pipeline they feed is proven end-to-end.

**Why this minimizes rework:** each step consumes only already-built, already-tested artifacts. Contracts (schemas, interfaces) are fixed *before* their consumers exist, so a change to a contract is a change to *one* not-yet-written consumer, not a refactor of three built ones. The one ordering people get wrong — UI first — is the most expensive, because a dashboard built against imagined API shapes gets rebuilt when the real shapes arrive.

---

## First Principles Implementation Guide

For each subsystem: the decisions to settle *before* coding, the approach *during*, and the validation *after*.

### Kafka pipeline
**Before:** finalize topic list, keys, partition counts, retention (done in `ARCHITECTURE.md §3.2`) — changing partition count later reshuffles keys. Decide at-least-once + idempotent consumers (we did). Decide serialization = Avro + registry.
**During:** idempotent producer; consumers commit offsets *after* successful store write (not before — that's how you lose data); bounded in-memory buffers; DLQ from day one; circuit breaker per external call.
**After:** double-delivery test (dedup), poison-message test (DLQ, no stall), store-outage test (pause + replay, no loss), partition-rebalance test.

### Telemetry ingestion
**Before:** OTLP as the contract (not a custom protocol); where normalization happens (gateway, not consumers); what the idempotency key is composed of.
**During:** validate at the edge, reject early with the standard error envelope; reactive backpressure; load-shed by signal value, not randomly; assign idempotency key at ingest so the whole downstream is replay-safe.
**After:** OTel-SDK smoke test end-to-end; load test to the shedding threshold (assert graceful, not fatal); malformed-payload test.

### Correlation engine
**Before:** the four scoring dimensions + initial weights (settled); window sizes; what counts as a candidate; that weights are **config, not code**.
**During:** keep the scorer a **pure function** (symptom + world snapshot → ranked candidates) so it's trivially unit-testable and deterministic; collect negative evidence explicitly; read from stores through narrow interfaces.
**After:** deterministic unit tests on fixed inputs; upstream-beats-downstream test; the golden-incident regression test; sensitivity check (small weight change ⇒ small ranking change, no cliffs).

### Dependency graph
**Before:** graph model (nodes incl. inferred resources; directed weighted edges); freshness/decay policy; in-memory + Postgres snapshot (not Neo4j — ADR-3), behind an interface.
**During:** build edges from assembled traces only (single source of truth); reverse index for upstream/downstream; decay on a timer; snapshot transactionally.
**After:** correctness test (known traces → known graph); decay test; rebuild-from-Kafka test; health-propagation test.

### RCA engine
**Before:** ranking = normalized aggregate + separation factor; confidence is a **heuristic, framed honestly** (ADR-6); evidence DAG is persisted and inspectable; feedback loop exists from the start.
**During:** version every analysis (`engine_version`); persist evidence with weights + refs; never emit a conclusion without its DAG; make re-analysis incremental for late data.
**After:** golden-incident test; "competing hypotheses" test (tight race → low confidence); explainability check (every candidate has inspectable evidence); feedback round-trips into the corpus.

### Dashboard
**Before:** the five pages + their exact API shapes (Pact contracts) — settle shapes with api-bff *before* building components; conclusion-first UX (no wall of graphs).
**During:** build against the contract, not mocks-of-convenience; React Flow for graphs, D3 only for the replay; WebSocket for live; deep-linkable routes.
**After:** contract tests green; the full investigation-loop E2E (find incident → RCA → evidence → replay); a11y + keyboard nav; loading/empty/error states exist.

---

## Definition of Done

A feature is complete only when **all** hold:

- ✅ **Implementation completed** — meets the issue's acceptance criteria; behind an interface if a second implementation is foreseeable.
- ✅ **Tests written** — unit (logic) + integration (Testcontainers) as applicable; intelligence changes update the golden-incident test.
- ✅ **Documentation updated** — `ARCHITECTURE.md`/API docs/runbook reflect the change; a new decision has an ADR.
- ✅ **Metrics exposed** — the feature emits its own telemetry to Pulse's meta-observability (it is itself observable).
- ✅ **Error handling added** — failures are caught, logged with context, and surfaced via the standard error envelope; no silent catches.
- ✅ **Failure scenarios considered** — retry/idempotency/backpressure/DLQ addressed where the feature touches the ingest or analysis path; degradation path known.
- ✅ **Local environment works** — `make up` + the feature runs end-to-end locally; CI green.

---

## Constraints (enforced, not aspirational)

**Do NOT:**
- **Redesign the architecture.** `ARCHITECTURE.md` is the source of truth; deviations go through an ADR + PR, not ad-hoc in code.
- **Create unnecessary microservices.** The five "engines" are **modules** in the `intelligence` deployable (ADR-2). Extract a service only at the documented split-points.
- **Build UI before backend foundations.** The dashboard (Week 5) comes after real incidents exist (Week 4). Building against mocks first is forbidden — it guarantees rework.
- **Overuse AI/ML.** Detection and RCA are rules + robust statistics (ADR-5). ML is Future Evolution, gated on a labelled corpus from the feedback loop.
- **Ignore scalability.** Volume paths (ingest/processing) scale horizontally on partitions; keys and partition counts are settled up front.
- **Ignore failure handling.** Idempotency, retries, DLQ, circuit breakers, backpressure are DoD items, not afterthoughts.

**Priority order when trading off:**
1. Correct architecture (consistency with `ARCHITECTURE.md`).
2. Reliable telemetry ingestion (no acked-then-lost data; idempotent).
3. Event-driven processing (replayable; loosely coupled).
4. Explainable incident analysis (evidence + honest confidence).
5. Production-quality engineering (tests, metrics, error handling, docs).

*End of PLAN.md*
