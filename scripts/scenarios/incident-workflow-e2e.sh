#!/usr/bin/env bash
# The full incident workflow, end to end, against the live stack.
#
#   telemetry → incident detected → RCA produced → webhook delivered once
#             → acknowledged → resolved → postmortem generated
#
# A regression suite, not a demo: every step is asserted and any violation
# exits non-zero. The fault is FluxLimit's Redis slowdown, so the RCA under
# test is the real one, not a seeded row.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

FLUXLIMIT_DIR="${FLUXLIMIT_DIR:-$HOME/Projects/fluxlimit}"
DEMO_REDIS=traya-demo-redis
APP_URL=http://localhost:8080/api/search
RECEIVER_PORT="${TRAYA_WEBHOOK_PORT:-9099}"
RECEIVER_LOG=/tmp/traya-webhook-receiver.jsonl
APP_PID=""
RECEIVER_PID=""
INCIDENT=""

cleanup() {
  [ -n "$APP_PID" ] && kill "$APP_PID" 2>/dev/null || true
  [ -n "$RECEIVER_PID" ] && kill "$RECEIVER_PID" 2>/dev/null || true
  docker rm -f "$DEMO_REDIS" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# A webhook receiver that records one JSON line per request, so the assertions
# can count deliveries and read the headers Traya claims to send.
start_receiver() {
  : >"$RECEIVER_LOG"
  python3 - "$RECEIVER_PORT" "$RECEIVER_LOG" <<'PY' &
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer

port, path = int(sys.argv[1]), sys.argv[2]

class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        with open(path, "a") as log:
            log.write(json.dumps({"headers": dict(self.headers), "body": body}) + "\n")
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass

HTTPServer(("127.0.0.1", port), Handler).serve_forever()
PY
  RECEIVER_PID=$!
  sleep 1
  kill -0 "$RECEIVER_PID" 2>/dev/null || fail "webhook receiver failed to start on :$RECEIVER_PORT"
  ok "webhook receiver listening on :$RECEIVER_PORT"
}

deliveries_for() {
  # deliveries_for <incident> <kind>
  psql_q "SELECT count(*) FROM webhook_deliveries
          WHERE incident_id='$1' AND kind='$2' AND status='delivered'"
}

received_count() {
  # received_count <kind>
  grep -c "\"X-Traya-Event\": \"$1\"" "$RECEIVER_LOG" 2>/dev/null || true
}

require_traya_up
reset_scenario_state fluxlimit redis
reset_workflow_state
start_receiver

log "minting an admin token and registering the webhook endpoint"
TOKEN_JWT=$(mint_token admin)
[ -n "$TOKEN_JWT" ] || fail "could not mint a token — is TRAYA_AUTH_SECRET exported?"
curl -sf -X POST "$INTELLIGENCE/api/v1/webhooks" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' \
  -d "{\"url\":\"http://127.0.0.1:$RECEIVER_PORT/hook\",\"secret\":\"scenario-secret\"}" >/dev/null \
  || fail "webhook registration failed"
curl -sf -X PUT "$INTELLIGENCE/api/v1/services/fluxlimit/owner" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' \
  -d '{"owner":"team-platform","contact":"#platform"}' >/dev/null \
  || fail "ownership registration failed"
ok "webhook and ownership registered"

# ---------------------------------------------------------------------------
# 1. telemetry → incident → RCA
# ---------------------------------------------------------------------------

log "starting a dedicated Redis for FluxLimit on :6380 (isolated from Traya's)"
docker rm -f "$DEMO_REDIS" >/dev/null 2>&1 || true
docker run -d --name "$DEMO_REDIS" -p 6380:6379 redis:7 >/dev/null
until docker exec "$DEMO_REDIS" redis-cli ping >/dev/null 2>&1; do sleep 1; done

log "launching the instrumented FluxLimit example app"
( cd "$FLUXLIMIT_DIR" && ./gradlew -q :examples:spring-boot:bootRun \
    > /tmp/fluxlimit-app.log 2>&1 ) &
APP_PID=$!
until curl -s -o /dev/null "$APP_URL?user=warmup" 2>/dev/null; do
  kill -0 "$APP_PID" 2>/dev/null || fail "app failed to start (see /tmp/fluxlimit-app.log)"
  sleep 3
done
ok "app is serving"

log "warm-up: 70s of healthy traffic to build Traya's baselines (Redis fast)"
load_for "$APP_URL" 70 6

log "injecting the Redis slowdown: ~110s of continuous CLIENT PAUSE past the 100ms timeout"
( for _ in $(seq 1 140); do
    docker exec "$DEMO_REDIS" redis-cli CLIENT PAUSE 1000 >/dev/null 2>&1 || true
    sleep 0.8
  done ) &
SLOW_PID=$!
load_for "$APP_URL" 110 6
kill "$SLOW_PID" 2>/dev/null || true
docker exec "$DEMO_REDIS" redis-cli CLIENT UNPAUSE >/dev/null 2>&1 || true
ok "slowdown window complete"

assert_top_hypothesis "redis" 240

INCIDENT=$(latest_incident)
[ -n "$INCIDENT" ] || fail "no incident recorded for $TENANT"
ok "incident $INCIDENT detected and analyzed"

# ---------------------------------------------------------------------------
# 2. the outbox drains and the webhook arrives exactly once per transition
# ---------------------------------------------------------------------------

await_sql "every outbox event to be published and planned" \
  "SELECT count(*) FROM incident_outbox WHERE tenant_id='$TENANT'
   AND (published_at IS NULL OR planned_at IS NULL)" "0" 120

await_sql "the OPENED webhook to be delivered" \
  "SELECT count(*) FROM webhook_deliveries WHERE incident_id='$INCIDENT'
   AND kind='OPENED' AND status='delivered'" "1" 120

[ "$(deliveries_for "$INCIDENT" OPENED)" = "1" ] \
  || fail "expected exactly one delivered OPENED webhook"
[ "$(received_count OPENED)" = "1" ] \
  || fail "receiver saw $(received_count OPENED) OPENED deliveries, expected exactly 1"
ok "OPENED delivered exactly once, to the endpoint and in the ledger"

log "checking the payload carries the diagnosis and its owner"
python3 - "$RECEIVER_LOG" <<'PY' || fail "webhook payload was missing required fields"
import json, sys
for line in open(sys.argv[1]):
    record = json.loads(line)
    if record["headers"].get("X-Traya-Event") != "OPENED":
        continue
    body = json.loads(record["body"])
    assert body["incident"]["id"].startswith("inc_"), "no incident id"
    assert body["incident"]["url"].endswith(body["incident"]["id"]), "no deep link"
    assert record["headers"].get("X-Traya-Signature", "").startswith("sha256="), "unsigned"
    assert record["headers"].get("X-Traya-Delivery", "").startswith("dlv_"), "no delivery id"
    owners = [s.get("owner") for s in body["incident"]["affected_services"]]
    assert "team-platform" in owners, f"ownership missing from payload: {owners}"
    sys.exit(0)
sys.exit(1)
PY
ok "payload carries the deep link, signature, delivery id and service owner"

# UPDATED is the signal-attach firehose and must never page anyone
UPDATED_DELIVERIES=$(psql_q "SELECT count(*) FROM webhook_deliveries
                             WHERE incident_id='$INCIDENT' AND kind='UPDATED'")
[ "$UPDATED_DELIVERIES" = "0" ] \
  || fail "signal noise was notified: $UPDATED_DELIVERIES UPDATED deliveries planned"
ok "signal updates were recorded without paging anyone"

# ---------------------------------------------------------------------------
# 3. acknowledge → resolve
# ---------------------------------------------------------------------------

log "acknowledging the incident"
curl -sf -X POST "$INTELLIGENCE/api/v1/incidents/$INCIDENT/ack" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' -d '{}' >/dev/null \
  || fail "acknowledge failed"
[ -n "$(psql_q "SELECT acknowledged_by FROM incidents WHERE id='$INCIDENT'")" ] \
  || fail "acknowledgement was not recorded"

# a second acknowledge must change nothing and page nobody
curl -sf -X POST "$INTELLIGENCE/api/v1/incidents/$INCIDENT/ack" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' -d '{}' >/dev/null
await_sql "the ACKNOWLEDGED webhook to be delivered exactly once" \
  "SELECT count(*) FROM webhook_deliveries WHERE incident_id='$INCIDENT'
   AND kind='ACKNOWLEDGED' AND status='delivered'" "1" 120
ok "acknowledgement is idempotent"

log "annotating and resolving"
curl -sf -X POST "$INTELLIGENCE/api/v1/incidents/$INCIDENT/annotations" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' \
  -d '{"body":"unpaused the demo redis"}' >/dev/null || fail "annotation failed"
curl -sf -X POST "$INTELLIGENCE/api/v1/incidents/$INCIDENT/resolve" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Content-Type: application/json' -d '{}' >/dev/null \
  || fail "resolve failed"

await_sql "the incident to be resolved" \
  "SELECT status FROM incidents WHERE id='$INCIDENT'" "resolved" 60
await_sql "the RESOLVED webhook to be delivered" \
  "SELECT count(*) FROM webhook_deliveries WHERE incident_id='$INCIDENT'
   AND kind='RESOLVED' AND status='delivered'" "1" 120
ok "resolution recorded and delivered"

# ---------------------------------------------------------------------------
# 4. postmortem
# ---------------------------------------------------------------------------

log "generating the postmortem"
POSTMORTEM=$(curl -sf "$INTELLIGENCE/api/v1/incidents/$INCIDENT/postmortem" \
  -H "Authorization: Bearer $TOKEN_JWT" -H 'Accept: text/markdown') \
  || fail "postmortem generation failed"

for section in "# Postmortem:" "## Impact" "## Root cause" "## Timeline" "## Responder notes"; do
  printf '%s' "$POSTMORTEM" | grep -qF "$section" \
    || fail "postmortem is missing the '$section' section"
done
printf '%s' "$POSTMORTEM" | grep -qi "redis" \
  || fail "postmortem does not name the root cause"
printf '%s' "$POSTMORTEM" | grep -qF "team-platform" \
  || fail "postmortem does not carry service ownership"
printf '%s' "$POSTMORTEM" | grep -qF "unpaused the demo redis" \
  || fail "postmortem does not include the responder note"
printf '%s' "$POSTMORTEM" | grep -qF "| Duration | ongoing |" \
  && fail "postmortem duration was not computed"

echo "$POSTMORTEM" > /tmp/traya-postmortem.md
ok "postmortem assembled with no manual input (/tmp/traya-postmortem.md)"

# ---------------------------------------------------------------------------

DEAD=$(psql_q "SELECT count(*) FROM webhook_deliveries WHERE tenant_id='$TENANT' AND status='dead'")
[ "$DEAD" = "0" ] || fail "$DEAD webhook deliveries were abandoned"

ok "incident workflow scenario passed: detected → diagnosed → delivered once → acknowledged → resolved → documented"
