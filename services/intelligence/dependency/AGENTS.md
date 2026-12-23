# services/intelligence/dependency

## Purpose

Builds the live caller to callee graph from spans.

## Ownership

- `TraceEdgeExtractor`, `DependencyGraph`, `InMemoryDependencyGraph`

## Local Contracts

- `downstream` means what a service calls (its providers); `upstream` means who calls it
- Decay runs on span time, but flushing and pruning use the current time, so replaying old spans does not rebuild the same graph
- Database callees are named with a `db:` prefix

## Work Guidance

- Per-tenant isolation in every query

## Verification

- `./gradlew :services:intelligence:dependency:test`

## Child DOX Index

None
