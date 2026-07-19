#!/usr/bin/env bash
# Chaos: overload the gateway and prove it LOAD-SHEDS instead of collapsing.
# A dedicated gateway with a tiny in-flight budget is driven by k6 (dockerised);
# the pass condition is 429s under peak AND the gateway still healthy after.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

PORT=8095
GW_PID=""
cleanup() { [ -n "$GW_PID" ] && kill "$GW_PID" 2>/dev/null || true; }
trap cleanup EXIT

require_infra

log "starting a gateway with a tiny in-flight budget (50) on :$PORT"
( cd "$TRAYA_ROOT" && GATEWAY_MAX_IN_FLIGHT=50 SERVER_PORT=$PORT OTLP_GRPC_PORT=0 \
    ./gradlew -q :services:telemetry-gateway:bootRun > /tmp/traya-loadshed-gw.log 2>&1 ) &
GW_PID=$!
until curl -sf "http://localhost:$PORT/ready" >/dev/null 2>&1; do
  kill -0 "$GW_PID" 2>/dev/null || fail "gateway failed to start (see /tmp/traya-loadshed-gw.log)"
  sleep 3
done
ok "gateway up on :$PORT"

log "running k6 load (0→300 VUs) — expecting 429 shedding, zero 5xx"
docker run --rm --network host \
  -e GATEWAY="http://localhost:$PORT" -e TRAYA_INGEST_TOKEN="$TOKEN" \
  -v "$TRAYA_ROOT/infrastructure/k6:/scripts:ro" \
  grafana/k6 run /scripts/gateway-load.js || fail "k6 thresholds failed — the gateway did not shed gracefully"

# survival: the gateway is still serving after the storm
curl -sf "http://localhost:$PORT/health" | grep -q '"status":"UP"' \
  || fail "gateway is not healthy after the load storm"
ok "gateway survived the overload and load-shed gracefully"
