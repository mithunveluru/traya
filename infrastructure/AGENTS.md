# infrastructure

## Purpose

The local stack and its schemas.

## Ownership

- `docker`: compose file, Kafka topics, Prometheus, Grafana
- `migrations`: Postgres through Flyway, ClickHouse through `docker/clickhouse/migrate.sh`
- `k6`: gateway load test
- `kubernetes` and `terraform` are empty placeholders

## Local Contracts

- Never edit an applied migration; add a new one
- ClickHouse migrations are tracked by file name
- Raw telemetry expires after 14 days, so old timestamps are deleted on arrival
- Postgres is published on 5433

## Work Guidance

- Local defaults only; no real credentials in this tree

## Verification

- `make up`, then every container healthy and both init jobs exited 0

## Child DOX Index

None
