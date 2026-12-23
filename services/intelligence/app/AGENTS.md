# services/intelligence/app

## Purpose

The running intelligence service: schedules detection, stores incidents and consumes Kafka.

## Ownership

- Detection loop, request series derived from spans, incident lifecycle and grouping, analysis persistence, feedback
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
- Detection judges Redis metric windows first, then series `ClickHouseSpanSeriesSource` derives from `spans` on every tick
- That source keeps the 15 s buckets it has read, one million at most for all tenants. It is only a cache: ClickHouse stays the source and a restart loses nothing
- Each tick reads the last two minutes of buckets again, counted back from the tenant's newest span. A span later than that counts with the next full read, at most five minutes and one tick on
- A tenant is read in full on every tick when a service calls more than 100 dependencies or the kept buckets are full, and not at all once its newest span ended before the recent window
- Span series are named `request.*` for what a service received and `dependency.<peer>.*` for what it called: `rate`, `error_ratio`, `duration.p95`, plus `request.rate_limited_ratio` (HTTP 429)
- `ClickHouseErrorSpanSource` counts a failure where it began: spans with a failed child are skipped, and a failed call counts against the service called, not the caller; it counts failed spans per name and target, the 200 most frequent, and traces a sample of each to its origin
- `SpanSeries` is pure and shares the windowing rules in `RedisSeriesStatsSource.window`
- A span without a kind counts as a request when it has no parent or no parent in the same service. A parent that ended more than five minutes before the buckets being read is not found
- Only the 20 busiest dependencies per service are judged
- A failed span read is counted in `traya_detection_span_read_failures_total` and never stops metric detection

- Counters become rates and histograms become `.count` rates plus `.p95`, or `.mean` without buckets, when a window is read (`SampleConversion`). Nothing converted is stored
- The interval in which a counter restarts has no rate, so a restart cannot breach
- Detection judges each attribute set on its own but reports per metric: it breaches with the first set and recovers with the last. The set is named in the breach reason, never in the metric name
- A firing set that goes silent still counts as firing for `traya.incident.stale-firing-ms`, the time after which the sweep settles its incident
- A series that still fires when no incident holds it breaches again, with its first onset. One closed in the database by setting only its `status` stays closed until the series recovers or goes silent
- A tick reads only series with a sample in the recent window
- Window chunks once read are kept in memory while their size in Redis is unchanged, until they pass `DetectorWindows.RETENTION`, about 200 MB at most. It is only a cache: Redis stays the source and a restart loses nothing

## Work Guidance

- Declare both data sources explicitly; defining one turns off Spring Boot's own

## Verification

- `./gradlew :services:intelligence:app:test` (needs Docker)
- Whole path: `scripts/scenarios/fluxlimit-redis-slowdown.sh`, which the current engine is expected to fail with exit 1

## Child DOX Index

None
