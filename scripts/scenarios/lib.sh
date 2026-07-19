#!/usr/bin/env bash
# Shared helpers for the reference-integration scenarios (PLAN Week 6).
# Each scenario drives a real third-party service through its signature
# failure and asserts Traya reaches the documented diagnosis — with zero
# Traya-specific code in the integrated app.
set -euo pipefail

TRAYA_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GATEWAY="${TRAYA_OTLP_ENDPOINT:-http://localhost:8085}"
INTELLIGENCE="${TRAYA_INTELLIGENCE_URL:-http://localhost:8083}"
TOKEN="${TRAYA_INGEST_TOKEN:-local-dev-token}"
TENANT="${TRAYA_TENANT:-tnt_local}"

log() { printf '\033[36m▸ %s\033[0m\n' "$*"; }
ok() { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() {
  printf '\033[31m✗ %s\033[0m\n' "$*" >&2
  exit 1
}

require_traya_up() {
  curl -sf "$GATEWAY/ready" >/dev/null 2>&1 || fail "gateway not ready at $GATEWAY — start it and 'make up'"
  curl -sf "$INTELLIGENCE/ready" >/dev/null 2>&1 || fail "intelligence not ready at $INTELLIGENCE"
  ok "Traya pipeline is up"
}

send_deploy() {
  # send_deploy <service> <version>
  curl -sf -X POST "$GATEWAY/api/v1/events" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    -d "{\"service\":\"$1\",\"event_type\":\"deploy\",\"version\":\"$2\",\
         \"occurred_at\":\"$(date -u '+%Y-%m-%dT%H:%M:%SZ')\",\
         \"idempotency_key\":\"deploy:$1:$2:$(date +%s)\"}" >/dev/null
  log "recorded deploy $1 $2"
}

# Polls Traya until an analyzed incident whose top hypothesis matches a regex
# appears (or times out). Reads the control plane directly for a self-contained
# assertion. Args: <expected-hypothesis-regex> [timeout-seconds]
assert_top_hypothesis() {
  local expect="$1" timeout="${2:-240}" waited=0
  log "waiting for Traya to detect and diagnose (expecting /$expect/)…"
  while [ "$waited" -lt "$timeout" ]; do
    local row
    row=$(docker exec traya-postgres-1 psql -U traya -d traya -tAc \
      "SELECT a.candidates FROM analysis_results a JOIN incidents i ON i.id = a.incident_id
       WHERE i.tenant_id = '$TENANT' AND i.detected_at > now() - interval '20 minutes'
       ORDER BY a.created_at DESC LIMIT 1" 2>/dev/null || true)
    if [ -n "$row" ]; then
      local hyp
      hyp=$(printf '%s' "$row" | python3 -c "import json,sys; print(json.load(sys.stdin).get('topHypothesis',''))" 2>/dev/null || true)
      if printf '%s' "$hyp" | grep -qE "$expect"; then
        ok "RCA top hypothesis: $hyp"
        return 0
      fi
      [ -n "$hyp" ] && log "current top hypothesis: $hyp (waiting for match)"
    fi
    sleep 10
    waited=$((waited + 10))
  done
  fail "timed out after ${timeout}s without an RCA matching /$expect/"
}

# Continuous load for a fixed duration — dense enough that a fault shows up
# clearly in per-interval metrics. Args: <base-url> <seconds> <users>
load_for() {
  local url="$1" seconds="$2" users="$3" u
  local end=$(( $(date +%s) + seconds )) pids u
  while [ "$(date +%s)" -lt "$end" ]; do
    pids=""
    for u in $(seq 1 "$users"); do
      # --max-time so a stalled request (a paused Redis) can never wedge the run
      curl -s -o /dev/null --max-time 5 "$url?user=user$u" &
      pids="$pids $!"
    done
    # wait only for these curls — a bare `wait` would also block on a
    # concurrently-running fault injector backgrounded by the caller
    wait $pids
    sleep 0.5
  done
}
