#!/usr/bin/env bash
# FluxLimit × Traya — the Redis slowdown scenario (PLAN Week 6).
#
# Redis slows past FluxLimit's command timeout → fail-closed denials → a 429
# storm. Traya should rank Redis as the source and the 429s as the symptom.
#
# The app is FluxLimit's public Spring Boot example at a pinned commit, with
# its Redis store switched on by configuration, and the stock OpenTelemetry
# Java agent. Telemetry settings are the agent's defaults.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

FLUXLIMIT_REPO=https://github.com/mithunveluru/fluxlimit
FLUXLIMIT_COMMIT=061f8bd65a8eac194a9d2a08c7c96df50b14cfa1
AGENT_VERSION=2.34.0
AGENT_SHA256=da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d

CACHE="${SCENARIO_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/traya-scenarios}"
LOGS="${SCENARIO_LOGS:-/tmp}"
APP_DIR="$CACHE/fluxlimit-$FLUXLIMIT_COMMIT"
AGENT="$CACHE/opentelemetry-javaagent-$AGENT_VERSION.jar"

DEMO_REDIS=traya-demo-redis
APP_URL=http://localhost:8080/api/search
APP_PID=""
SLOW_PID=""

cleanup() {
  local status=$?
  status=$(scenario_status "$status")
  [ -n "$SLOW_PID" ] && kill "$SLOW_PID" 2>/dev/null || true
  # the next run needs the port back
  [ -n "$APP_PID" ] && kill "$APP_PID" 2>/dev/null && wait "$APP_PID" 2>/dev/null || true
  docker rm -fv "$DEMO_REDIS" >/dev/null 2>&1 || true
  exit "$status"
}
trap cleanup EXIT

fetch_app() {
  git init -q "$APP_DIR"
  if ! git -C "$APP_DIR" cat-file -e "$FLUXLIMIT_COMMIT" 2>/dev/null; then
    log "fetching FluxLimit $FLUXLIMIT_COMMIT"
    git -C "$APP_DIR" fetch -q --depth 1 "$FLUXLIMIT_REPO" "$FLUXLIMIT_COMMIT"
  fi
  git -C "$APP_DIR" checkout -q --detach "$FLUXLIMIT_COMMIT"
  [ -z "$(git -C "$APP_DIR" status --porcelain)" ] || fail "$APP_DIR has local changes"
}

fetch_agent() {
  if [ ! -f "$AGENT" ]; then
    log "fetching the OpenTelemetry Java agent $AGENT_VERSION"
    curl -sSfL -o "$AGENT" \
      "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v$AGENT_VERSION/opentelemetry-javaagent.jar"
  fi
  echo "$AGENT_SHA256  $AGENT" | sha256sum -c --quiet || {
    rm -f "$AGENT"
    fail "the agent download does not match its pinned checksum"
  }
}

require_traya_up
mkdir -p "$CACHE" "$LOGS"
fetch_app
fetch_agent
log "building the FluxLimit example with its Redis module"
( cd "$APP_DIR" && ./gradlew -q --no-daemon \
    -I "$TRAYA_ROOT/scripts/scenarios/fluxlimit-redis.init.gradle.kts" :examples:spring-boot:bootJar )

# idempotent: a second run inside the correlation window must not inherit the first
reset_scenario_state fluxlimit

log "starting a dedicated Redis for FluxLimit on :6380 (isolated from Traya's)"
docker rm -fv "$DEMO_REDIS" >/dev/null 2>&1 || true
docker run -d --name "$DEMO_REDIS" -p 6380:6379 redis:7 >/dev/null
timeout 60 bash -c "until docker exec $DEMO_REDIS redis-cli ping >/dev/null 2>&1; do sleep 1; done" \
  || fail "the demo Redis did not start"

log "launching the FluxLimit example app under the OpenTelemetry agent"
# the example's own limit of 5 per 10s would reject most of the healthy traffic
OTEL_SERVICE_NAME=fluxlimit \
OTEL_EXPORTER_OTLP_ENDPOINT="$GATEWAY" \
OTEL_EXPORTER_OTLP_HEADERS="Authorization=Bearer%20$TOKEN" \
  java -javaagent:"$AGENT" -jar "$APP_DIR"/examples/spring-boot/build/libs/spring-boot-*-SNAPSHOT.jar \
  --fluxlimit.redis.enabled=true \
  --fluxlimit.redis.uri=redis://localhost:6380 \
  --fluxlimit.redis.command-timeout=100ms \
  --fluxlimit.failure-policy=deny \
  --fluxlimit.limit=100 \
  >"$LOGS/fluxlimit-app.log" 2>&1 &
APP_PID=$!
deadline=$((SECONDS + 180))
until curl -s -o /dev/null --max-time 5 "$APP_URL?user=warmup" 2>/dev/null; do
  [ "$SECONDS" -lt "$deadline" ] || fail "app did not answer (see $LOGS/fluxlimit-app.log)"
  kill -0 "$APP_PID" 2>/dev/null || fail "app failed to start (see $LOGS/fluxlimit-app.log)"
  sleep 3
done
ok "app is serving"

# Traya judges nothing before it has five minutes of history
log "warm-up: 7 min of healthy traffic to build Traya's baselines (Redis fast)"
responses=$(load_for "$APP_URL" 420 6)
log "healthy responses: $responses"
mostly 200 "$responses" || fail "the app was not healthy before the fault"

log "injecting the Redis slowdown: ~110s of continuous CLIENT PAUSE past the 100ms timeout"
FAULT_START=$(date +%s)
# overlapping 1s pauses (re-issued every 0.8s) keep Redis effectively frozen;
# every rate-limit check now exceeds the command timeout and fails closed to 429
( for _ in $(seq 1 140); do
    docker exec "$DEMO_REDIS" redis-cli CLIENT PAUSE 1000 >/dev/null 2>&1 || true
    sleep 0.8
  done ) &
SLOW_PID=$!
# keep the same traffic flowing — now it fails closed into 429s
responses=$(load_for "$APP_URL" 110 6)
kill "$SLOW_PID" 2>/dev/null || true
docker exec "$DEMO_REDIS" redis-cli CLIENT UNPAUSE >/dev/null 2>&1 || true
log "responses during the slowdown: $responses"
mostly 429 "$responses" || fail "the slowdown did not take hold"
ok "slowdown window complete"

for table in spans metrics; do
  rows=$(ch "SELECT count() FROM $table WHERE tenant_id='$TENANT' AND service_name='fluxlimit' AND ts >= fromUnixTimestamp($FAULT_START)")
  [ "$rows" -gt 0 ] || fail "no FluxLimit $table from the slowdown reached Traya"
done

# Redis latency is the source; the 429 storm on fluxlimit is the victim symptom.
# the blamed service itself, not a redis metric on some other service
assert_top_hypothesis " (in|on) (db:)?redis( |$)" 240
ok "FluxLimit scenario passed — Traya blamed Redis, not the rate limiter"
