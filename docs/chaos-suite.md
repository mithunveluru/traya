# Chaos & Resilience Suite (Issue #15)

Traya watches other systems fail; it must not fail the ways it diagnoses. Every
check here proves **both** properties the plan demands: Traya **survives** the
failure **and** behaves correctly (sheds, replays without loss, or diagnoses the
source).

The proofs live in two places — automated integration tests that run in CI, and
live-stack scripts that inject real container failures.

## Coverage map

| Failure mode | Survives | Correct behaviour | Proof |
|---|---|---|---|
| **Load spike / overload** | gateway stays up, 0% 5xx | load-sheds (429) before OOM | `scripts/chaos/gateway-loadshed.sh` (k6, 300 VUs vs a 50 budget) |
| **Store outage (ClickHouse down mid-ingest)** | consumers pause, offsets uncommitted | full replay on recovery, **no data loss** | `scripts/chaos/store-outage.sh` (live) + `StreamProcessorIntegrationTest.clickhouseOutagePausesConsumptionAndReplaysOnRecovery` (CI) |
| **Redis slowdown** | pipeline unaffected | RCA blames Redis (source), 429s = victim | `scripts/scenarios/fluxlimit-redis-slowdown.sh` |
| **Poison / duplicate messages** | stream never stalls | poison → DLQ, duplicate → dedup no-op | `StreamProcessorIntegrationTest` (DLQ + double-delivery, CI) |
| **Service crash → topology change** | graph keeps serving | stale edge decays, health drops | `InMemoryDependencyGraphTest.staleEdgesArePruned` (CI) |
| **Hop latency injection** | — | correlation localises to the slow hop via traces | golden RCA test + FluxLimit (the redis hop) |
| **Intelligence-tier persistence failure** | detection keeps running | the failed transition is not banked, so the breach re-fires next tick with its original onset | `LeaderFailoverIntegrationTest.aBreachThatFailsToPersistKeepsItsWindowAndFiresOnceOnRecovery` (CI) |
| **Scheduler leader dies** | followers keep consuming | a follower is promoted, detection resumes, no duplicate incident | `LeaderFailoverIntegrationTest` (CI) + `SchedulerLeaseIntegrationTest.aFollowerIsPromotedWhenTheLeaderStopsGracefully` |
| **Leader's Postgres session killed** | replica stays up | the leader demotes itself, the lock frees, a follower takes it | `SchedulerLeaseIntegrationTest.aLeaderThatLosesItsSessionDemotesItselfAndTheLockIsFreed` (`pg_terminate_backend`, CI) |
| **All replicas contending at once** | — | exactly one wins, the rest stay followers | `SchedulerLeaseIntegrationTest.exactlyOneReplicaWinsWhenAllContendAtOnce` (8 threads, CI) |
| **Webhook endpoint failing** | delivery engine keeps running | bounded exponential backoff, then `dead` with the last error recorded | `WebhookSenderIntegrationTest.aFailingEndpointIsRetriedLaterRatherThanImmediately` / `deliveryIsAbandonedOnceTheAttemptBudgetIsSpent` (CI) |
| **Webhook endpoint unreachable** | tick completes | failure recorded, never thrown into the sweep | `WebhookSenderIntegrationTest.anUnreachableEndpointFailsWithoutThrowing` (CI) |
| **Relay replayed after a crash** | — | events publish and plan at-least-once, deliveries stay exactly one per endpoint | `IncidentWorkflowIntegrationTest.theRelayPublishesAndPlansEachEventExactlyOnce` (CI) |
| **Full responder workflow** | — | detected → diagnosed → delivered once → acknowledged → resolved → postmortem | `scripts/scenarios/incident-workflow-e2e.sh` (live, weekly CI) |
| **Mid-sustain-window handoff** | — | the pending `FOR` window survives in Redis and fires under the new leader with the original onset | `LeaderFailoverIntegrationTest.aPendingSustainWindowSurvivesLeaderDeathAndFiresUnderTheNewLeader` (CI) |

## Live-stack results (observed)

- **gateway-loadshed:** 115,482 requests over 50 s → 62,029 shed (429), 53,453
  accepted (202), **http_req_failed 0.00%**, gateway healthy afterward. Graceful
  degradation, not collapse.
- **store-outage:** 15 metrics ingested during a full ClickHouse stop all
  replayed on recovery — **zero data loss**.

## Running it

```sh
make up                          # full local stack
# gateway (:8085) + stream-processor running against the stack
scripts/chaos/run-all.sh         # gateway load-shed + store-outage
```

`run-all.sh` needs Docker (it runs k6 and toggles the ClickHouse container) and
a checkout of FluxLimit for the RCA scenario. The k6 image (`grafana/k6`) is
pulled on first run.

## CI / scheduled

The integration-test proofs (outage replay, DLQ, dedup, decay, retry) run on
every push via `./gradlew build` (Testcontainers). The **live-stack chaos
suite** — which needs to stop/start real containers and run k6 — is wired as a
**scheduled + manually-dispatchable** workflow (`.github/workflows/chaos.yml`),
per the plan's "CI or a scheduled job".
