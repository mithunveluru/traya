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
- Every time that is stored or compared comes from the injected `java.time.Clock`, never `System.currentTimeMillis()`, SQL `now()` or a column default
- `TRAYA_CLOCK_REAL_START_MS`, `TRAYA_CLOCK_SIM_START_MS` and `TRAYA_CLOCK_SPEED` run that clock from a simulated start for replay; set all three or none
- `@Scheduled` intervals are in clock time and go through `clockWiring.realMillis`; callers do not divide them by the speed
- Thread sleeps, Kafka polls, retry backoff and token expiry stay on real time

- Counters become rates and histograms become `.count` rates plus `.p95`, or `.mean` without buckets, when a window is read (`SampleConversion`). Nothing converted is stored
- The interval in which a counter restarts has no rate, so a restart cannot breach
- Detection judges each attribute set on its own but reports per metric: it breaches with the first set and recovers with the last. The set is named in the breach reason, never in the metric name
- A tick reads only series with a sample in the recent window
- Window chunks once read are kept in memory while their size in Redis is unchanged. It is only a cache: Redis stays the source and a restart loses nothing

## Work Guidance

- Declare both data sources explicitly; defining one turns off Spring Boot's own

## Verification

- `./gradlew :services:intelligence:app:test` (needs Docker)
- Whole path: `scripts/scenarios/fluxlimit-redis-slowdown.sh`, which the current engine is expected to fail with exit 1

## Child DOX Index

None
