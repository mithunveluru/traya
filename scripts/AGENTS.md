# scripts

## Purpose

Checks that need the running stack.

## Ownership

- `scenarios`: a real external service driven into failure, asserting the diagnosis
- `chaos`: infrastructure failures, asserting survival and data integrity

## Local Contracts

- Scripts exit non-zero when the claim they test is false
- State cleanup deletes every incident of the scenario's tenant, `tnt_local` by default, and the spans, metrics and detector windows of the scenario's services only
- New integrations use standard OpenTelemetry and get no Traya-specific code

## Work Guidance

- Bash with `set -euo pipefail`; shared helpers in each folder's `lib.sh`

## Verification

- `make chaos`
- `scripts/scenarios/fluxlimit-redis-slowdown.sh`

## Child DOX Index

None
