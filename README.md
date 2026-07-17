# Traya

Intelligent observability and incident-intelligence platform. Architecture and
roadmap: [ARCHITECTURE.md](ARCHITECTURE.md) · [PLAN.md](PLAN.md).

## Quick start

```sh
make hooks   # enable Conventional Commit + formatting git hooks
make up      # start local infra (Kafka, ClickHouse, Postgres, Redis, schema-registry)
make test    # backend unit + integration tests
make lint    # Spotless + Checkstyle + Prettier/ESLint
make down    # stop local infra
```

Requires: Java 21, Docker + Compose, Node 22 + pnpm.
