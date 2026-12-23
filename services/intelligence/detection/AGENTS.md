# services/intelligence/detection

## Purpose

Turns a series statistic over time into fired and recovered transitions.

## Ownership

- `Rule`, `RuleSet`, `SeriesState`, `Severity`

## Local Contracts

- First matching rule wins; order in `detection-rules.yml` is intent
- Rules see converted names: the latency of histogram `x` is `x.p95` or `x.mean`, and `x.count` is its traffic, which must not match a latency rule
- A rule with `histogram-counts: true` also takes every series known to be the count of a histogram, whatever its name
- A rule's `metric` is one glob or several with commas between them, case-sensitive
- What is left of a resource (free, idle, available) has its own rule ahead of the one for the resource in use
- A rule's `worse` direction is the only one that breaches; use `both` only when the harmful direction is unknown
- A breach must hold for the rule's `for` time before it fires
- A breaching series keeps the baseline from before the breach until it recovers
- Every firing ends in a recovery, also when it is cut off after 30 minutes
- Onset is the first breach observation, not the moment it fires
- Severity adds a tier for magnitude to a tier for the number of affected services

## Work Guidance

- No I/O and no clock reads; time is passed in

## Verification

- `./gradlew :services:intelligence:detection:test`

## Child DOX Index

None
