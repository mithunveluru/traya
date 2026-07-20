#!/usr/bin/env bash
# FluxLimit × Traya — the Redis slowdown scenario (PLAN Week 6).
#
# Redis slows past FluxLimit's command timeout → fail-closed denials → a 429
# storm. Traya should rank the Redis latency (upstream, temporally leading) as
# the source and the 429s as the victim symptom.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

FLUXLIMIT_DIR="${FLUXLIMIT_DIR:-$HOME/Projects/fluxlimit}"
DEMO_REDIS=traya-demo-redis
APP_URL=http://localhost:8080/api/search
APP_PID=""

cleanup() {
  [ -n "$APP_PID" ] && kill "$APP_PID" 2>/dev/null || true
  docker rm -f "$DEMO_REDIS" >/dev/null 2>&1 || true
}
trap cleanup EXIT

require_traya_up
# idempotent: a second run inside the correlation window must not inherit the first
reset_scenario_state fluxlimit redis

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
# overlapping 1s pauses (re-issued every 0.8s) keep Redis effectively frozen;
# every rate-limit check now exceeds the command timeout and fails closed to 429
( for _ in $(seq 1 140); do
    docker exec "$DEMO_REDIS" redis-cli CLIENT PAUSE 1000 >/dev/null 2>&1 || true
    sleep 0.8
  done ) &
SLOW_PID=$!
# keep the same traffic flowing — now it fails closed into 429s
load_for "$APP_URL" 110 6
kill "$SLOW_PID" 2>/dev/null || true
docker exec "$DEMO_REDIS" redis-cli CLIENT UNPAUSE >/dev/null 2>&1 || true
ok "slowdown window complete"

# Redis latency is the source; the 429 storm on fluxlimit is the victim symptom.
assert_top_hypothesis "redis" 240
ok "FluxLimit scenario passed — Traya blamed Redis, not the rate limiter"
