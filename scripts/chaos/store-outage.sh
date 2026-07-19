#!/usr/bin/env bash
# Chaos: ClickHouse dies mid-ingest. Prove the stream-processor pauses (offsets
# uncommitted) and replays on recovery with NO DATA LOSS — the reliability
# guarantee that lets Traya diagnose outages without suffering them.
#
# Requires the gateway (:8085) and stream-processor running against the stack.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

GATEWAY="${TRAYA_OTLP_ENDPOINT:-http://localhost:8085}"
MARK="outage.$(date +%s)"
BEFORE=15
DURING=15

require_infra
curl -sf "$GATEWAY/ready" >/dev/null 2>&1 || fail "gateway not ready at $GATEWAY"

send() {
  # send N metrics with the outage marker as the metric name suffix
  local n="$1" phase="$2" batch="[" sep="" i
  for i in $(seq 1 "$n"); do
    batch+="$sep{\"serviceName\":\"chaos-svc\",\"name\":\"$MARK.$phase\",\
      \"timestampUnixNano\":$(( $(date +%s%N) + i )),\"value\":$i}"
    sep=","
  done
  batch+="]"
  curl -sf -X POST "$GATEWAY/telemetry/metrics" -H "Authorization: Bearer $TOKEN" \
    -H 'Content-Type: application/json' -d "$batch" >/dev/null
}

log "phase 1: $BEFORE metrics with ClickHouse healthy"
send "$BEFORE" before
sleep 8
[ "$(ch "SELECT count() FROM metrics WHERE name = '$MARK.before'")" = "$BEFORE" ] \
  || fail "baseline metrics did not land — pipeline unhealthy before the test"
ok "baseline landed ($BEFORE rows)"

log "killing ClickHouse mid-stream"
$COMPOSE stop clickhouse >/dev/null 2>&1

log "phase 2: $DURING metrics while ClickHouse is DOWN (must not be lost)"
send "$DURING" during
sleep 10  # give the processor time to try, fail, and pause on uncommitted offsets

log "recovering ClickHouse"
$COMPOSE start clickhouse >/dev/null 2>&1
until ch "SELECT 1" >/dev/null 2>&1; do sleep 2; done

log "waiting for the paused batch to replay…"
deadline=$(( $(date +%s) + 90 ))
while [ "$(date +%s)" -lt "$deadline" ]; do
  got=$(ch "SELECT count() FROM metrics WHERE name = '$MARK.during'")
  [ "${got:-0}" -ge "$DURING" ] && break
  sleep 5
done

got=$(ch "SELECT count() FROM metrics WHERE name = '$MARK.during'")
[ "${got:-0}" -ge "$DURING" ] \
  || fail "DATA LOSS: only $got of $DURING outage-window metrics replayed"
ok "all $DURING outage-window metrics replayed — zero data loss on recovery"
