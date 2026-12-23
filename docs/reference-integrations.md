# Reference Integrations (Issue #14)

**Goal:** prove Traya is generic — that any OpenTelemetry-instrumented service
integrates the same way and gets the same explainable RCA, with **zero
Traya-specific code in the integrated service**. Traya is fed nothing but
standard OTLP.

FluxLimit is the **implemented, self-asserting reference**, though Traya has not
passed it on the public code yet. FlowSight and
ClearClause are documented against the same pattern; their scenarios are
adapted to their real (surveyed) architectures below.

---

## The integration pattern (applies to any service)

Six steps, none of which touch Traya's code:

1. **Export OTLP to the gateway.** Point traces and metrics at the telemetry
   gateway (`http://<host>:8085/v1/{traces,metrics}`, or gRPC `:4317`) with
   `Authorization: Bearer <ingest-token>`. Use the OTel SDK or the
   OTel Java agent (FluxLimit) / `opentelemetry-instrument` (zero-code) — Traya can't tell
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

These and the two fixes below came from an earlier, unpublished FluxLimit
integration with hand-made gauges and a second `redis` SDK. The numbers quoted
are from that setup, not from the public code.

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
restored. Nothing was omitted to make the RCA come out right.

Pinned by `RcaFlowIntegrationTest.incidentIsAnalyzedFromItsVictimEvenWhenTheProviderBreachedFirst`,
which seeds exactly that race (provider `detect` at seq 1, victim `attach` at
seq 2) and asserts the symptom is the victim's. Mutating the selection back to
the source role fails it.

---

## FluxLimit — Redis slowdown (implemented, not passing yet)

**Shape:** Java rate-limiter library; the runnable `examples/spring-boot` app
is the integration surface. Redis-backed token buckets, fail-closed.

**Setup:** the public example at a pinned commit, unmodified.

- `scripts/scenarios/fluxlimit-redis.init.gradle.kts` puts the `fluxlimit-redis`
  module on the example's classpath from outside the checkout
- Application properties switch the Redis store on, set a 100 ms command
  timeout and fail closed. The limit is raised from 5 to 100 per 10 s, because
  the example's own value rejects most of the healthy traffic
- The OpenTelemetry Java agent, pinned by version and sha256, with only
  `OTEL_SERVICE_NAME`, `OTEL_EXPORTER_OTLP_ENDPOINT` and
  `OTEL_EXPORTER_OTLP_HEADERS` set. Everything else is the agent's default

**Scenario** (`scripts/scenarios/fluxlimit-redis-slowdown.sh`): 7 minutes of healthy
traffic → `CLIENT PAUSE` the dedicated Redis for ~110 s → Redis commands exceed
the timeout → fail-closed → 429 storm → up to 240 s for the diagnosis.

### What the agent sends

Captured from agent 2.34.0 with a local OTLP receiver in place of the gateway.
Metrics go out every 60 s over `http/protobuf`; sums and histograms are
cumulative.

| Signal | Healthy | Redis paused |
| --- | --- | --- |
| server span `GET /api/search` | 200, p50 27 ms | 94% are 429, status stays unset |
| client span `EVALSHA`, `db.system=redis` | no errors, p50 7 ms | 88% `ERROR` with a `CancellationException`, p50 101 ms |
| requests with an `EVALSHA` child | all | about half; FluxLimit skips Redis for a moment after each failure |
| `http.server.request.duration` (histogram, s) | one series, status 200 | a second series, status 429 |
| `jvm.*` | steady | steady |

- There is no Redis metric and no 429 gauge. The agent's metrics are
  `http.server.request.duration`, `jvm.*` and its own exporter counters
- Every span and metric belongs to `fluxlimit`. Redis appears only as an
  attribute on the client spans, so Traya's graph gets the edge
  `fluxlimit → db:redis` but no telemetry is stored under `db:redis`

### Why the current engine is expected to miss it

1. **No incident opens.** Detection reads metrics only and needs 10 samples
   older than 90 s. One export a minute gives an ordinary series about 7 samples
   in the whole run. The series that do reach 10 are JVM ones, which stay
   steady, and at best `http.server.request.duration`, which gets there in
   the last minute and stays under the threshold because it is a cumulative total.
2. **Redis could not be named anyway.** Candidates are described by the service
   that emitted them, so the failed calls would read
   `N error spans in fluxlimit 'EVALSHA'`, which does not name Redis.

The first point was checked by running a Python port of the detector over the
capture; the second is from reading the correlation code. Neither is a run
against Traya itself.

**Repeatability:** the script calls `reset_scenario_state fluxlimit`, which
clears the tenant's incidents and this service's telemetry and detector windows.
Intelligence also keeps detector and graph state in memory, so repeated runs go
through `scripts/scenarios/repeat.sh`, which gives each run its own tenant.

**Exit status:** 0 is the right diagnosis, 1 is a wrong or missing one, 2 means
the run broke before there was anything to judge.

**Automation:** `.github/workflows/integration.yml` runs it weekly and on
demand, with a `runs` input for repeats on one stack. It prints the pass count
and uploads the logs.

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
running, Docker and Java 21. The script downloads FluxLimit and the agent into
`~/.cache/traya-scenarios` (`SCENARIO_CACHE` moves it), provisions its own Redis,
runs the fault, and exits non-zero if Traya's diagnosis doesn't name Redis.
