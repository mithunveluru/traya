# scripts

## Purpose

Checks that need the running stack.

## Ownership

- `scenarios`: a real external service driven into failure, asserting the diagnosis
- `chaos`: infrastructure failures, asserting survival and data integrity

## Local Contracts

- Scripts exit non-zero when the claim they test is false
- A scenario exits 0 for the right diagnosis, 1 for a wrong or missing one, 2 when it broke before a verdict
- State cleanup deletes every incident of the scenario's tenant, `tnt_local` by default, and the spans, metrics and detector windows of the scenario's services only. A cleanup error fails the run
- Cleanup cannot reach the state intelligence keeps in memory, so repeated runs go through `scenarios/repeat.sh`, one tenant per run
- Integrations run public code at a pinned commit, unmodified, with the stock OpenTelemetry agent. No Traya-specific code, and no telemetry setting chosen to suit the detector

## Work Guidance

- Bash with `set -euo pipefail`; shared helpers in each folder's `lib.sh`

## Verification

- `make chaos`
- `scripts/scenarios/fluxlimit-redis-slowdown.sh`; the current engine is expected to exit 1, see `docs/reference-integrations.md`

## Child DOX Index

None
