#!/usr/bin/env bash
# Shared helpers for the reference-integration scenarios (PLAN Week 6).
# Each scenario drives a real third-party service through its signature
# failure and asserts Traya reaches the documented diagnosis — with zero
# Traya-specific code in the integrated app.
set -euo pipefail

TRAYA_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
GATEWAY="${TRAYA_OTLP_ENDPOINT:-http://localhost:8085}"
PROCESSOR="${TRAYA_PROCESSOR_URL:-http://localhost:8082}"
INTELLIGENCE="${TRAYA_INTELLIGENCE_URL:-http://localhost:8083}"
TOKEN="${TRAYA_INGEST_TOKEN:-local-dev-token}"
TENANT="${TRAYA_TENANT:-tnt_local}"

log() { printf '\033[36m▸ %s\033[0m\n' "$*"; }
ok() { printf '\033[32m✓ %s\033[0m\n' "$*"; }
fail() {
  printf '\033[31m✗ %s\033[0m\n' "$*" >&2
  exit 1
}

pg() {
  docker exec traya-postgres-1 psql -v ON_ERROR_STOP=1 -U "${POSTGRES_USER:-traya}" -d "${POSTGRES_DB:-traya}" "$@"
}
ch() {
  docker exec traya-clickhouse-1 clickhouse-client --user "${CLICKHOUSE_USER:-traya}" --password "${CLICKHOUSE_PASSWORD:-traya}" --database traya -q "$1"
}

# Exit status of a scenario: 0 the diagnosis was right, 1 it was wrong or
# missing, 2 the run broke before there was anything to judge. Scenarios call
# this first in their EXIT trap: anything that fails without a verdict is a 2.
VERDICT=""
scenario_status() {
  if [ "$1" -ne 0 ] && [ -z "$VERDICT" ]; then echo 2; else echo "$1"; fi
}

# Clears the state a previous run of THIS scenario would leave behind.
# Correlation looks back ~16 minutes, so without this a second run inside that
# window inherits the first run's spans and can reach a wrong conclusion.
# Scoped to the tenant and the scenario's own services — never a blanket wipe.
# Intelligence also keeps detector and graph state in memory, which this cannot
# reach; repeat.sh gives every run its own tenant for that reason.
# Args: the service names the scenario emits telemetry for.
reset_scenario_state() {
  local services=("$@") list
  list=$(printf "'%s'," "${services[@]}")
  list="${list%,}"

  pg -q -1 \
    -c "DELETE FROM rca_feedback WHERE incident_id IN (SELECT id FROM incidents WHERE tenant_id='$TENANT')" \
    -c "DELETE FROM evidence WHERE analysis_id IN (SELECT a.id FROM analysis_results a JOIN incidents i ON i.id=a.incident_id WHERE i.tenant_id='$TENANT')" \
    -c "DELETE FROM analysis_results WHERE incident_id IN (SELECT id FROM incidents WHERE tenant_id='$TENANT')" \
    -c "DELETE FROM incident_events WHERE incident_id IN (SELECT id FROM incidents WHERE tenant_id='$TENANT')" \
    -c "DELETE FROM incident_services WHERE incident_id IN (SELECT id FROM incidents WHERE tenant_id='$TENANT')" \
    -c "DELETE FROM incident_series WHERE incident_id IN (SELECT id FROM incidents WHERE tenant_id='$TENANT')" \
    -c "DELETE FROM incidents WHERE tenant_id='$TENANT'" || fail "could not clear old incidents"

  # telemetry from the previous run, which would otherwise sit inside the
  # correlation window and be mistaken for evidence of this one
  ch "DELETE FROM spans WHERE tenant_id='$TENANT' AND service_name IN ($list)" || fail "could not clear old spans"
  ch "DELETE FROM metrics WHERE tenant_id='$TENANT' AND service_name IN ($list)" || fail "could not clear old metrics"

  # detector baselines are derived state; stale windows would skew the z-scores
  for service in "${services[@]}"; do
    docker exec traya-redis-1 sh -c \
      "redis-cli --scan --pattern 'win:$TENANT:$service:*' | xargs -r redis-cli DEL" >/dev/null \
      || fail "could not clear detector windows"
  done

  log "cleared prior state for ${services[*]}"
}

require_traya_up() {
  curl -sf "$GATEWAY/ready" >/dev/null 2>&1 || fail "gateway not ready at $GATEWAY — start it and 'make up'"
  curl -sf "$PROCESSOR/ready" >/dev/null 2>&1 || fail "stream processor not ready at $PROCESSOR"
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
  local expect="$1" timeout="${2:-240}" waited=0 hyp
  log "waiting for Traya to detect and diagnose (expecting /$expect/)…"
  while [ "$waited" -lt "$timeout" ]; do
    hyp=$(pg -tAc \
      "SELECT a.candidates->>'topHypothesis' FROM analysis_results a JOIN incidents i ON i.id = a.incident_id
       WHERE i.tenant_id = '$TENANT' AND i.detected_at > now() - interval '20 minutes'
       ORDER BY a.created_at DESC LIMIT 1") || fail "could not read Traya's diagnosis"
    if printf '%s' "$hyp" | grep -qE "$expect"; then
      VERDICT=right
      ok "RCA top hypothesis: $hyp"
      return 0
    fi
    [ -n "$hyp" ] && log "current top hypothesis: $hyp (waiting for match)"
    sleep 10
    waited=$((waited + 10))
  done
  # a dead pipeline has not given a wrong answer, it has given none
  curl -sf "$GATEWAY/ready" >/dev/null || fail "gateway is no longer ready"
  curl -sf "$PROCESSOR/ready" >/dev/null || fail "stream processor is no longer ready"
  curl -sf "$INTELLIGENCE/ready" >/dev/null || fail "intelligence is no longer ready"
  VERDICT=wrong
  report_diagnosis || true
  fail "no RCA matching /$expect/ after ${timeout}s"
}

# What Traya concluded for this tenant, right or wrong.
report_diagnosis() {
  log "what Traya reported for $TENANT:"
  pg -c "SELECT i.id, i.title, i.status, i.severity, i.detected_at, a.confidence,
                coalesce(a.candidates->>'topHypothesis', '(not analyzed)') AS top_hypothesis
         FROM incidents i LEFT JOIN LATERAL (
           SELECT candidates, confidence FROM analysis_results
           WHERE incident_id = i.id ORDER BY created_at DESC LIMIT 1) a ON true
         WHERE i.tenant_id = '$TENANT' ORDER BY i.detected_at"
}

# Continuous load for a fixed duration — dense enough that a fault shows up
# clearly in per-interval metrics. Prints the responses it got as
# "<count>x<status>" pairs. Args: <base-url> <seconds> <users>
load_for() {
  local url="$1" seconds="$2" users="$3" codes
  codes=$(mktemp)
  local end=$(( $(date +%s) + seconds )) pids u
  while [ "$(date +%s)" -lt "$end" ]; do
    pids=""
    for u in $(seq 1 "$users"); do
      # --max-time so a stalled request (a paused Redis) can never wedge the run
      curl -s -o /dev/null -w '%{http_code}\n' --max-time 5 "$url?user=user$u" >>"$codes" &
      pids="$pids $!"
    done
    # wait only for these curls — a bare `wait` would also block on a
    # concurrently-running fault injector backgrounded by the caller
    wait $pids || true
    sleep 0.5
  done
  sort "$codes" | uniq -c | awk '{printf "%sx%s ", $1, $2}'
  rm -f "$codes"
}

# True when most responses load_for counted had this status.
# Args: <status> <counts>
mostly() {
  awk -v want="$1" -v RS=' ' -Fx '{ n += $1 } $2 == want { hits = $1 } END { exit !(hits * 2 > n) }' <<<"$2"
}
