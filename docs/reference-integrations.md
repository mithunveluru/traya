# Reference Integrations (Issue #14)

**Goal:** prove Traya is generic — that any OpenTelemetry-instrumented service
integrates the same way and gets the same explainable RCA, with **zero
Traya-specific code in the integrated service**. Traya is fed nothing but
standard OTLP.

FluxLimit is the **implemented, self-asserting reference**. FlowSight and
ClearClause are documented against the same pattern; their scenarios are
adapted to their real (surveyed) architectures below.

---

## The integration pattern (applies to any service)

Six steps, none of which touch Traya's code:

1. **Export OTLP to the gateway.** Point traces and metrics at the telemetry
   gateway (`http://<host>:8085/v1/{traces,metrics}`, or gRPC `:4317`) with
   `Authorization: Bearer <ingest-token>`. Use the OTel SDK (FluxLimit) or the
   OTel Java agent / `opentelemetry-instrument` (zero-code) — Traya can't tell
   the difference.
2. **Trace the failing hop as a distinct service.** The dependency graph is
   built from parent→child span pairs across services. Make the fault-prone
   dependency (Redis, the OCR service, Qdrant) its own span/service so Traya
   infers the `caller → provider` edge. The provider is then a candidate the
   directionality term can rank as **source**.
3. **Emit the user-facing symptom as a gauge** whose value spikes under the
   fault (a 429 rate, an upload-latency, a queue depth). Traya baselines the
   window median, so a gauge that jumps from a steady baseline reads cleanly;
   a monotonic counter does not.
4. **Emit a saturation metric that stays flat** (CPU / memory) so Traya can
   report *negative evidence* ("not resource-bound") and rule out the obvious
   wrong answer.
5. **Inject the fault reproducibly** (pause/slow the dependency, kill the
   worker) for long enough to clear the detection `FOR` window (~60–90 s).
6. **Assert the RCA** — poll until an analyzed incident's top hypothesis names
   the true source. `scripts/scenarios/lib.sh::assert_top_hypothesis` does this.

### Hard-won principles (learned building FluxLimit, now general)

- **Only mark the *faulting* service's spans `ERROR`.** A 429 is the expected
  rate-limit response, not a server fault; error status belongs on the hop that
  actually failed. This is semantic accuracy, not scoring management.
- **Emit every signal you have — including co-symptoms.** A throughput metric
  that collapses during an outage is an *effect*, and Traya now ranks it below
  the dependency that failed (see the scoring note below). Integrations do not
  withhold data to get a correct answer.
- **Keep the fault on a store isolated from Traya's own.** FluxLimit runs
  against a dedicated Redis on `:6380`; slowing it never perturbs Traya's
  detector windows on `:6379`.

### The scoring fix this integration forced

Building FluxLimit exposed a real defect in `CandidateScorer`: the two
structural terms **double-counted proximity**. `topological` scored
distance-from-symptom (the victim's own service scored 1.0 at zero hops, a
provider only 0.5) and `directionality` then scored causal direction again.
Net effect: a knock-on anomaly on the victim out-scored the dependency that
actually broke by ~0.085 — so the only way to get a correct RCA was to delete
signals from the integration, which is not an integration at all.

The terms are now separated by concern:

- **topological** = blast-path *membership* — flat across the dependency
  closure, penalised outside it. It answers "could this carry the failure?".
- **directionality** = causal direction — a failing **provider** and a
  **change on the victim itself** both score 1.0 (a deploy is the commonest
  self-inflicted outage), another **anomaly on the victim** scores 0.35 (a
  co-symptom), and a **consumer** scores 0.15 (a co-victim).

Measured on the live scenario with the co-symptom restored:

| candidate | score |
| --- | --- |
| `567 error spans in redis 'EVAL'` (provider — the real cause) | **0.848** |
| `fluxlimit.requests z=-100` (throughput collapse on the victim) | 0.779 |

Pinned by `CandidateScorerTest.providerFailureOutranksCoSymptomOnTheVictimService`
and guarded by the golden-incident test, whose ranking is unchanged.

### The symptom-selection fix it also forced

Ranking correctly is not enough if the analysis starts from the wrong service.
Detection is a **race**: a failing provider's own metric (`redis.command.duration`)
can breach before the user-facing symptom it causes (the 429 storm). Analysis
used to start from whichever series breached first — so when the provider won,
Traya asked "what broke Redis?", searched *downstream of a leaf*, found nothing,
and inverted the story.

`IncidentAnalyzer.symptomFor` now analyses an incident from its **victim**,
whichever series fired first. Grouping has already labelled the consumer-ward
service the victim, so starting there points the search back down the
dependency chain. The original first-breach logic remains as the fallback for
single-service incidents that have no victim row.

This is what let the last withheld signal — `redis.command.duration` — be
restored. **FluxLimit now emits every signal it has**; nothing is omitted to
make the RCA come out right.

Pinned by `RcaFlowIntegrationTest.incidentIsAnalyzedFromItsVictimEvenWhenTheProviderBreachedFirst`,
which seeds exactly that race (provider `detect` at seq 1, victim `attach` at
seq 2) and asserts the symptom is the victim's. Mutating the selection back to
the source role fails it.

---

## FluxLimit — Redis slowdown (implemented ✓)

**Shape:** Java rate-limiter library; the runnable `examples/spring-boot` app
is the integration surface. Redis-backed token buckets, fail-closed.

**Instrumentation** (`examples/spring-boot`, all additive, behind config):
- `TrayaTelemetry` — two OTel SDKs (`fluxlimit`, `redis`) exporting OTLP to the
  gateway.
- `RedisTelemetryStore` — decorates the store: a `fluxlimit` client span whose
  child `redis` server span carries the errored hop when a command exceeds the
  timeout. Gives the `fluxlimit → redis` edge and the source evidence.
- `HttpTelemetryFilter` — roots each request in a `fluxlimit` span, emits
  `fluxlimit.rate_limited` (the 429 gauge), `fluxlimit.requests` (throughput,
  a co-symptom) and `process.cpu.utilization`.
- `redis.command.duration` — mean command latency on the `redis` service, the
  same telemetry a Redis exporter would emit. It may breach before the 429s it
  causes; the victim-perspective fix below is what makes that safe to emit.

**Scenario** (`scripts/scenarios/fluxlimit-redis-slowdown.sh`): warm up healthy
traffic → `CLIENT PAUSE` the dedicated Redis for ~110 s → Redis commands exceed
the 100 ms timeout → fail-closed → 429 storm.

**Traya's verdict (real run):**
- Symptom: analysed from `fluxlimit`, the **victim** — even on runs where a
  Redis- or CPU-side series breached first.
- Top hypothesis: **`637 error spans in redis 'EVAL'` — score 0.873** → Redis is the **source**.
- Negative evidence: `process.cpu.utilization normal (z=-1.4) on fluxlimit — not resource-bound`.

**Traya changes required:** one general detection rule (`overload`, on
`*rate_limited*`), and the scoring correction described above — both general
fixes, neither scenario-specific tuning.

**Repeatability:** the script calls `reset_scenario_state fluxlimit redis`
before it starts, clearing this tenant's incidents, its own services'
telemetry, and their detector windows. Without that, a second run inside the
~16-minute correlation window inherits the first run's spans and can reach a
wrong conclusion. Scoped to the scenario's own services — never a blanket wipe.

**Automation:** `.github/workflows/integration.yml` runs this weekly and on
demand. Set the repository variable `FLUXLIMIT_REPO` to point at a FluxLimit
checkout; without it the job reports a skip rather than passing on nothing.

---

## FlowSight — OCR service degradation (planned)

**Surveyed reality (differs from the original plan):** the Spring backend calls
the Python `receipt-ocr` service over **synchronous HTTP** (`java.net.http.HttpClient`,
`ReceiptOcrClientService`) with a **Tesseract fallback** — there is **no message
queue**. So the queue-depth story is replaced by the accurate one:

> **Adapted scenario:** `receipt-ocr` crash-loops / slows → the backend's OCR
> HTTP calls time out → receipt-upload latency climbs (each upload waits out the
> OCR timeout before falling back). Traya localizes to the `receipt-ocr` hop —
> the OCR stage, not the DB or the API — and the timeline shows the OCR failure
> preceding the latency climb.

**Integration (zero app code, via a `docker-compose.traya.yml` override):**
- Backend: OTel **Java agent** (`-javaagent`, `JAVA_TOOL_OPTIONS`) — auto-traces
  the upload endpoint and the `HttpClient` call to `receipt-ocr`, and exports
  JVM/HTTP metrics. `OTEL_EXPORTER_OTLP_ENDPOINT`, `OTEL_EXPORTER_OTLP_HEADERS`,
  `OTEL_SERVICE_NAME=flowsight-backend`.
- `receipt-ocr`: `opentelemetry-instrument` (FastAPI auto-instrumentation) so
  the trace propagates and `receipt-ocr` is a real service node with the errored
  spans when it crash-loops.
- `extra_hosts: host.docker.internal:host-gateway` so both containers reach the
  gateway on the host.
- Fault: `docker kill --signal=STOP flowsight-receipt-ocr` (freeze) or a
  crash-loop restart; symptom is the upload-latency / OCR-failure gauge.

**Expected RCA:** symptom = upload latency on `flowsight-backend` (victim);
source = error/slow spans on `receipt-ocr`; negative evidence = backend CPU/DB
pool normal (rules out the DB and API).

---

## ClearClause — Qdrant latency (planned)

**Surveyed reality:** FastAPI + Celery 5.4 (Redis broker) + Qdrant, and it
**already ships `opentelemetry-instrumentation-fastapi`** — half the plumbing
exists.

> **Scenario (matches the plan):** Qdrant latency ↑ → Celery RAG tasks slow →
> queue backlog grows. Traya ranks **Qdrant** as source; negative evidence
> (worker CPU/memory normal) rules out starvation.

**Integration (extends the existing OTel setup):**
- Point the existing FastAPI instrumentation's OTLP exporter at Traya's gateway
  (`OTEL_EXPORTER_OTLP_ENDPOINT`, `..._HEADERS`, `OTEL_SERVICE_NAME=clearclause`).
- Add `opentelemetry-instrumentation-celery` and `-redis`, and time
  `qdrant.search.duration` as a span on a `qdrant` service (so it's the ranked
  provider).
- Emit per-queue Celery backlog as the symptom gauge; keep worker CPU flat for
  negative evidence.
- Fault: a latency proxy in front of Qdrant (toxiproxy) or Qdrant CPU pressure.

**Expected RCA:** symptom = RAG task latency / queue backlog on `clearclause`
(victim); source = slow `qdrant.search` spans on `qdrant`; negative evidence =
worker CPU normal.

---

## Running the implemented scenario

```sh
make up                                  # Traya infra + services
scripts/scenarios/fluxlimit-redis-slowdown.sh
```

Requires the gateway (`:8085`), stream-processor, and intelligence (`:8083`)
running, Docker, and a local checkout of FluxLimit (`FLUXLIMIT_DIR`, default
`~/Projects/fluxlimit`). The script provisions its own Redis, runs the fault,
and exits non-zero if Traya's diagnosis doesn't name Redis.
