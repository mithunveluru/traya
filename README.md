# Traya

Intelligent observability and incident-intelligence platform. Architecture and
roadmap: [ARCHITECTURE.md](ARCHITECTURE.md) · [PLAN.md](PLAN.md).

## Quick start

```sh
make hooks   # enable commit style + formatting git hooks
make up      # start local infra with topics, migrations, monitoring
make seed    # insert the local dev tenant
make test    # backend unit + integration tests
make lint    # Spotless + Checkstyle + Prettier/ESLint
make down    # stop local infra
```

Local endpoints: Kafka `localhost:9092`, schema-registry `:8081`, ClickHouse `:8123`,
Postgres `:5433`, Redis `:6379`, Prometheus `:9090`, Grafana `:3000`.

Telemetry gateway (`./gradlew :services:telemetry-gateway:bootRun`): OTLP/gRPC `:4317`,
OTLP/HTTP + JSON test endpoints + Prometheus remote-write on `:8085`
(`/v1/{metrics,logs,traces}`, `/telemetry/{metrics,logs,traces}`, `/api/v1/write`).
Ingest auth: `Authorization: Bearer local-dev-token` locally (`TRAYA_INGEST_TOKENS`
takes `token=tenant,...`).

Deploy webhook (call from CI after every deploy — "what changed" is the #1 correlation input):

```sh
curl -X POST http://localhost:8085/api/v1/events \
  -H 'Authorization: Bearer local-dev-token' -H 'Content-Type: application/json' \
  -d '{"service":"payment","event_type":"deploy","version":"2.3.1",
       "occurred_at":"2026-01-16T10:00:00Z","idempotency_key":"deploy:payment:2.3.1"}'
```

Dashboard (`pnpm --filter @traya/dashboard dev` → http://localhost:5173): sign in by
pasting the output of `make token`. Pages: Overview, Dependencies, and per-incident
Details / RCA / Replay — all deep-linkable. Requires api-bff (:8084) running.

Requires: Java 21, Docker + Compose, Node 22 + pnpm.
