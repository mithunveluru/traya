# services/intelligence/detection

## Purpose

Turns a series statistic over time into fired and recovered transitions.

## Ownership

- `Rule`, `RuleSet`, `SeriesState`, `Severity`

## Local Contracts

- First matching rule wins; order in `detection-rules.yml` is intent
- A breach must hold for the rule's `for` time before it fires
- Onset is the first breach observation, not the moment it fires
- Severity adds a tier for magnitude to a tier for the number of affected services

## Work Guidance

- No I/O and no clock reads; time is passed in

## Verification

- `./gradlew :services:intelligence:detection:test`

## Child DOX Index

None
