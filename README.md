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

Requires: Java 21, Docker + Compose, Node 22 + pnpm.
