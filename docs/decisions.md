# Decisions

Newest last. Each entry says what, why and what was rejected.

## D1 Start from the audited commit

Work starts from `9d716ed`, the commit the audit was written against, so findings and line references match. New Postgres migrations start at `V10` to leave room for parallel work. A database that already has `V10` refuses a lower number, so parallel work must be renumbered if it lands later.

## D2 Accelerated replay with an injected clock

Benchmark cases last 12 to 70 minutes and there are 735 of them, so real-time replay of the whole set is not practical. Intelligence will read time from an injectable clock. For evaluation the clock runs faster than real time and telemetry timestamps are shifted onto it with their offsets preserved, which also keeps them inside the 14-day ClickHouse TTL. A few cases are replayed in real time to check both paths agree.

Rejected: shifting timestamps only (too slow), and calling detection as a library (skips the gateway, Kafka and the stores, which is what needs testing).

## D3 One tenant per benchmark case

Detector windows, the dependency graph, incidents and correlation are all keyed by tenant, so a fresh tenant isolates each case and allows several to run side by side on one stack.

Rejected: wiping the stores between cases (slow, and consumers keep state in memory).

## D4 Split by service and fault, not by run

Repeated runs of the same fault can be close to identical; two `front-end_f2` runs in RE3 Sock Shop carry the same root-cause log line. All runs of one system, service and fault go to the same side of the split.

Rejected: a random split over cases (leaks near-duplicates into held-out).

## D5 Pin the benchmark version

Replaced by D8.

RCAEval is pinned to Zenodo record `14590730`, which is what the general record `14504480` resolves to, with MD5 checked on download.

## D6 Heavy runs happen on GitHub Actions

The full stack plus the OpenTelemetry Demo needs more memory and disk than the development machine has free. Unit tests run locally; full replays, chaos runs and the live demo run in workflows, which also makes the numbers rerunnable by anyone.

## D7 Testcontainers 1.21.4

Docker 29 refuses the API version Testcontainers 1.20.4 asks for, so every container test fails on current GitHub runners and on any fresh machine. 1.21.4 is the release that fixes it. It is set through `testcontainers.version` in the root build, because Spring Boot's dependency management overrides the version a module asks for.

Rejected: 2.x, which renames modules for no gain here, and pinning `api.version` in a home directory, which a clean clone does not have.

## D8 Benchmark data from Hugging Face

Replaces D5. Zenodo answers GitHub's runners with 403, so RCAEval now comes from the authors' Hugging Face copy, pinned to revision `8b6c06a7a15bcecdbf70b611a13b789c5925dc17`, checksummed and fetched per case. On 258 development cases its metrics, injection times and baseline ranks equal the originals. Its logs do not: times are rounded to seconds and some messages lost a character. That is accepted because nothing scored reads logs. Three held-out cases cannot be identified in this copy and count as missing.

Rejected: getting round the block, and the authors' figshare copy, one 4.4 GB archive that every shard would have to stream whole.

## D9 The FluxLimit scenario uses public code and agent defaults

The scenario runs FluxLimit's public example at a pinned commit with the stock OpenTelemetry Java agent, pinned by version and sha256. A Gradle init script adds the Redis module, so the checkout stays unmodified. The export interval, temporality and metric names are the agent's defaults, because a setup tuned to the detector would only show that Traya can diagnose telemetry made for it. The current engine is expected to fail; that is the baseline.

Rejected: publishing the hand-made gauges, and shortening the 60 s export interval to give the detector more samples.

## D10 What counts as abnormal

On development cases the old detector raised 63 false alarms an hour. Dips, bursts the median deviation does not see, and moves of a few percent caused most of them; the trend rule about 5%. So:

- Each rule names the direction that is worse. Unknown metrics still count both ways
- A move is scaled by the widest of the MAD, the 5th to 95th percentile spread, and 5% of the median
- The trend rule is gone. It fired at a ratio of 1.5 whatever the baseline said
- A baseline needs ten samples over at least five minutes, so nothing is judged in a series' first minutes
- While a breach lasts it is judged by the baseline from before it. The sliding one absorbed the fault and declared recovery after a median of 30 s
- The recent window holds at least three samples, so one odd point on a slowly exported series does not decide
- Every rule waits 60 s. Resource metrics used to wait 90 s, which let the victims' latency alarms open first

The values were compared on development cases only, with an offline copy of the detector. Floors from 2% to 10% gave nearly the same result, so 5% is not a fitted value.

Rejected: raising the thresholds, which hides real faults and leaves the causes in place, and a seasonality model, because the recordings are too short to test one.

## D11 Request series come from stored spans

Each detection pass asks ClickHouse for request rate, error ratio, 429 ratio and p95 latency per service, and the same per called dependency, in 15 s buckets. Nothing is kept between passes, so late or replayed spans are counted right and a restart loses nothing (since changed, see D16). The span kind is kept as the attribute `span.kind`; for spans without one, a span whose parent is in another service counts as a request.

Ratios never scale by less than one failed request in a typical bucket, rates by less than their chance variation, and latencies by less than 1 ms. Buckets under five requests give no ratio or latency. A rise in traffic alone is not a breach; a drop is.

The cost is about a quarter of a core per tenant sending a million spans in 30 minutes, measured on synthetic spans. Finding active tenants reads the whole `ts` column, which has not been measured with weeks of history. If ClickHouse is down, metric detection goes on and the failure is counted.

Rejected: counters in Redis, which count replayed spans twice, and rollup tables, until the query cost is a problem.

## D12 Each series is timed at its own change

Root-cause analysis used to give every metric the same time, 90 s before the onset, and judged it by everything since. Healthy samples in that window hid real changes: with the baseline of D10, the right service dropped from 41 to 31 of 59 when told the fault time. The likeliest single shift in level (CUSUM) now sets the time, and the series is judged by its values since then. A series already back to normal is judged by the whole window.

A change just after the onset used to score a flat 0.1. It now fades over the settle time, because a measured change trails the real one by an export interval or more. Detection does not locate changes; doing so there would let a few odd samples count as a move.

The engine version is `rca-1.1.0`, since rankings change.

Rejected: starting at the onset instead of 90 s before it. It does nearly as well when the onset is exact, but a detected onset is late.

## D13 The FluxLimit scenario warms up for seven minutes

It used to send 70 s of healthy traffic before the fault. D10 needs five minutes of history, so the detector could not react however clear the fault: 0 of 5 again, with no incident. On development cases, judging after 60 s instead of 300 s raises false alarms from 1.4 to 9.4 an hour in the offline comparison, so the rule stays and the scenario got longer. The fault, the load and the telemetry are unchanged. A fault in the first five minutes of a service's life is missed; that is a known limit.

## D14 Windows keep raw points and what they mean

A cumulative counter used to be judged as a level and a histogram as its running count and sum, so a tripled request rate or a slower p95 went unseen. Points now carry their temporality, start time and buckets. Detection turns counters into rates and histograms into a request rate and a p95 when it reads them. Points with different start times are never subtracted, so a restart is not a drop. Exponential histograms are kept.

Each attribute set is its own series, up to 500 per service; the rest are dropped and counted. An incident still names the plain metric: it opens with the first set that breaches and recovers with the last.

A window is 45 minutes in two-minute Redis hashes keyed by sample time, so a redelivered point overwrites itself. Series reported every second cost about three times the memory they did, slower ones less. Windows written before this change are not read, so detection has no history for the first minutes after the upgrade.

More HTTP requests are not an alarm, the same as for request rates from spans (D11). A drop is.

Rejected: one sorted set per series (292 KB against 64 KB for 35 minutes at one second), one overflow series past the cap (it mixes unrelated values again), and converting in the gateway (it would need the point before).

Known limits: pods told apart only by resource attributes share a series, a series first seen during a fault has no baseline, and Prometheus remote-write counters carry no type and are still read as levels.

## D15 A failed call counts against the service that was called

Failed spans used to count against the service that sent them. In FluxLimit that blamed the app for a paused Redis in five of five runs. In the RE3 development cases it blamed `checkoutservice` for calls to a broken `emailservice`, which cost five answers when told the fault time.

A span whose own child failed is now skipped, because it only passes the failure on. It is not skipped when the same call worked on a retry, which has to start after the failed one ended. A failed call counts against, in this order: the one service that has a child span under it, `peer.service` or the database it names, the same for the client span it is part of, the one service where calls of that name to that address go when they work, and the server address. A message that could not be sent counts against the broker. A span that is not a call counts against its own service, as before.

Some calls that end in an error are not the callee's failure. A rejected request counts against the caller: HTTP 4xx except 408, 425 and 429, and the gRPC codes for a bad request. gRPC overload (8) and conflict (10) still count against the callee. A call the caller cancelled (gRPC 1) counts against nobody when something else failed beside it, and against its target when nothing did: it was then given up because it hung.

A failed call makes its target a dependency of the caller when that call is scored, even if the graph has no edge for it.

Failed spans are counted per name and target, for the 200 most frequent pairs, and 20 of each are traced to their origin. When a failed child is outside those pairs, or in a service nobody asked about, its parent's count goes to where the child points, one step further and no deeper. The first version joined every failed span: on three million spans with half of them failed it ran out of memory at 1.2 GB. This one takes 2 to 3 s and at most 190 MB there, also when every failed call has a name of its own.

This moved up from Phase 3, because Phase 2 could not pass without it. Three reviews found wrong blame in the versions before this one; each case they showed is now a test, or listed below.

Known limits:

- A callee that sent no spans and is not named in the call is only found if the same call worked within the lookback
- A call that fails inside the caller, such as a DNS error or an empty connection pool, still counts against the callee
- Without `span.kind`, a function that does nothing but call one service looks the same as the call itself, so its own bug counts against that service
- A failed call the caller had coped with hides a later failure in that caller's own code, unless that code has a span
- A handler that fails by itself and then cancels its open calls looks the same as one whose call hung. Calls cancelled over HTTP carry no status that says so and count against the callee
- Two calls in a row to the same target, the first failing and the second working, look like a retry, so the caller is blamed as well
- With more than 200 failing pairs, such as span names with ids in them, a failure can count against the address of the callee or, without `span.kind`, against the caller
- Of a service outside the dependency closure, its own failing dependency is not looked for
- Where one operation has several origins, their counts and first-seen times are estimates from the sample, but the evidence shows them as exact. An origin with under about 5% of the failures can be missed
- A callee known only by its address, such as a pod IP, is not matched to the service of that name

Rejected: blaming both ends, since the caller then ties with the cause; and weighing failed spans less, which hides the evidence.

## D16 Span buckets are kept between ticks

Every tick used to read 31 minutes of spans again for every tenant (D11). The 15 s buckets already read now stay in memory. A tick reads the last two minutes again, counted back from the tenant's newest span, and everything every five minutes. ClickHouse stays the source: a restart reads it in full once and gets the same answer.

A span up to two minutes behind the newest one counts on the next tick, a later one within five minutes. Without `span.kind`, a span that far outlives its parent in the same service can count as a request until the next full read. A tenant with no span since the onset is not read at all, and a time index lets the search for active tenants skip its rows.

On a million generated spans in about 30 minutes, a steady tick went from 1.1 to 0.5 s of ClickHouse CPU without `span.kind` and from 1.4 to 0.3 s with it. The first tick after a start costs the same as before. At most a million buckets are kept, about 70 MB. A tenant that does not fit, or has a service with more than 100 dependencies, is read in full every time.

Rejected: materialized views and rollup tables, because the cache was enough and they count replayed spans twice.

## D17 A baseline is ten minutes, chosen this time

The detector was meant to look back 15 minutes, but the old cap of 720 samples cut that to about 10.5 for series reported every second. Time-bounded windows (D14) restored the full 15, and four `carts_f4` faults that used to be found were missed: the noise of the recordings' first minutes stayed in the baseline and widened it.

An offline comparison on all 375 development cases, metrics only:

| Baseline | False alarms/h | Detected | First alarm on the faulty service |
| --- | --- | --- | --- |
| 6 min | 2.1 | 100% | 66.4% |
| 8 min | 1.6 | 99.5% | 67.7% |
| 10 min | 1.4 | 98.9% | 68.5% |
| 12 min | 1.4 | 98.7% | 67.5% |
| 15 min | 1.4 | 97.3% | 67.5% |

The differences are small. Ten minutes is a middle, not a clear winner. Slow series still reach back up to 30 minutes for their ten samples. Root-cause analysis keeps its own 15 minutes, because ten made no difference where a service graph exists.

## D18 A silent series is not a healthy one

A firing attribute set that stopped reporting used to be forgotten at once: the recovery of another set closed the incident, and when the silent set came back still broken nothing was reported. It now counts as firing for as long as the stale sweep allows, five minutes. A series that still fires when no incident holds it breaches again, with its first onset. An incident closed by hand in the database stays closed until the series recovers or goes silent.

What is left of a resource (free, idle, available) has its own rules, worse when it falls. The count of any histogram is traffic, known from its type and not from its name.

Window chunks in memory are dropped once past retention and bounded at about 200 MB by estimated size, not by sample count. Before, they grew until the service ran out of memory.

Known limits:

- The benchmark recordings have no free, idle or available metrics, so nothing here shows how often those rules raise false alarms. An idle count also falls when a pool is merely busy
- A fall in the count of any histogram is a breach, also where less is better, such as how often a request waited for a connection
- A state kept as an attribute (`system.memory.usage{state=free}`) is still judged by the metric name, and names such as `free_memory_bytes` match none of the new rules
