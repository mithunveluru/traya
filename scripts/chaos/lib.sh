#!/usr/bin/env bash
# Shared helpers for the chaos / resilience suite (PLAN Week 6, issue #15).
# Every check proves BOTH that Traya survives the failure AND that it behaves
# correctly (sheds, replays without loss, or diagnoses the fault).
set -euo pipefail

TRAYA_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE="docker compose -f $TRAYA_ROOT/infrastructure/docker/docker-compose.yml"
TOKEN="${TRAYA_INGEST_TOKEN:-local-dev-token}"

log() { printf '\033[36m▸ %s\033[0m\n' "$*"; }
ok() { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() {
  printf '\033[31m✗ %s\033[0m\n' "$*" >&2
  exit 1
}

ch() {
  docker exec traya-clickhouse-1 clickhouse-client --user "${CLICKHOUSE_USER:-traya}" --password "${CLICKHOUSE_PASSWORD:-traya}" --database traya -q "$1" 2>/dev/null
}

require_infra() {
  ch "SELECT 1" >/dev/null 2>&1 || fail "ClickHouse not reachable — run 'make up'"
  docker exec traya-kafka-1 true 2>/dev/null || fail "Kafka container not running — run 'make up'"
  ok "local infra is up"
}
