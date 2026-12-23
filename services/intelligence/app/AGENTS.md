# services/intelligence/app

## Purpose

The running intelligence service: schedules detection, stores incidents and consumes Kafka.

## Ownership

- Detection loop, incident lifecycle and grouping, analysis persistence, feedback
- Redis, ClickHouse and Postgres adapters for the module interfaces

## Local Contracts

- Postgres is the source of truth for incidents
- Incident ids are `inc_`, analysis ids are `ana_`
- Every analysis is a new versioned row
- Tenant comes from the forwarded JWT on every endpoint
- The dependency graph is rebuilt by replaying traces from the start on every boot

## Work Guidance

- Declare both data sources explicitly; defining one turns off Spring Boot's own

## Verification

- `./gradlew :services:intelligence:app:test` (needs Docker)
- Whole path: `scripts/scenarios/fluxlimit-redis-slowdown.sh`, which the current engine is expected to fail with exit 1

## Child DOX Index

None
