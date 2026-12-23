#!/usr/bin/env bash
# Benchmark run on a fresh stack: SPLIT, SPEED, WORKERS, DATASETS and SHARD come from the environment.
# With SHARD=I/N it stops after collecting; merge.sh scores the shards together.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

SPLIT="${SPLIT:-ci}"
SPEED="${SPEED:-10}"
WORKERS="${WORKERS:-2}"
SHARD="${SHARD:-}"
RUN="${RUN:-$(date +%Y%m%d%H%M%S)}"
OUT="$PWD/eval/results/$SPLIT-$RUN${SHARD:+-shard-${SHARD/\//-of-}}"
# inherited settings could point the services at another stack; everything here uses the defaults
unset KAFKA_BOOTSTRAP_SERVERS SCHEMA_REGISTRY_URL REDIS_HOST REDIS_PORT
unset POSTGRES_URL POSTGRES_USER POSTGRES_PASSWORD POSTGRES_DB
unset CLICKHOUSE_URL CLICKHOUSE_USER CLICKHOUSE_PASSWORD CLICKHOUSE_DB
COMPOSE="docker compose -p traya --env-file /dev/null -f infrastructure/docker/docker-compose.yml"
read -ra SELECT <<<"--split $SPLIT ${SHARD:+--shard $SHARD} ${DATASETS:+--datasets $DATASETS}"
export TRAYA_AUTH_SECRET="$(head -c 32 /dev/urandom | base64 | tr -d '=+/')"
export EVAL_DATA="${EVAL_DATA:-$HOME/.cache/traya-eval}"

fail() { echo "eval: $*" >&2; exit 1; }

# the run needs empty stores and deletes them afterwards, so never take over a stack somebody is using
require_free() {
  local existing
  existing="$($COMPOSE ps -aq)" || fail "cannot ask docker for running stacks"
  [ -z "$existing" ] || fail "a traya stack already exists, remove it with 'make down' first"
  for port in 8082 8083 8085; do
    ! (: <"/dev/tcp/127.0.0.1/$port") 2>/dev/null || fail "something already listens on :$port"
  done
}
require_free

mkdir -p "$OUT"
PIDS=()
OWNED=
cleanup() {
  if [ ${#PIDS[@]} -gt 0 ]; then
    kill "${PIDS[@]}" 2>/dev/null || true
    for _ in $(seq 20); do kill -0 "${PIDS[@]}" 2>/dev/null || break; sleep 1; done
    kill -9 "${PIDS[@]}" 2>/dev/null || true
  fi
  if [ -n "$OWNED" ]; then
    $COMPOSE down -v >/dev/null 2>&1 || echo "eval: could not remove the stack, run '$COMPOSE down -v'" >&2
  fi
}
trap cleanup EXIT

[ -d eval/.venv ] || python3 -m venv eval/.venv
eval/.venv/bin/pip install -q -r eval/requirements.txt
py() { eval/.venv/bin/python "eval/$1" "${@:2}"; }

py replay.py download "${SELECT[@]}"
./gradlew -q bootJar

# the steps above can take long enough for somebody to start a stack
require_free
OWNED=1
$COMPOSE up -d --wait kafka schema-registry clickhouse postgres redis
$COMPOSE run --rm --no-deps kafka-init
$COMPOSE run --rm --no-deps clickhouse-init
$COMPOSE run --rm --no-deps flyway

# new stores hold no earlier run, so simulated time can start over
rm -f "$EVAL_DATA/simulated-until-ms"
# taken after the slow setup, because the simulated clock starts here
py replay.py env "${SELECT[@]}" --run "$RUN" --speed "$SPEED" >"$OUT/eval.env"
set -a; . "$OUT/eval.env"; set +a
rm "$OUT/eval.env"

for service in telemetry-gateway:8085 stream-processor:8082 intelligence/app:8083; do
  dir="${service%:*}"
  java -Xmx768m -jar services/"$dir"/build/libs/*-SNAPSHOT.jar >"$OUT/${dir%%/*}.log" 2>&1 &
  PIDS+=($!)
done
for port in 8085 8082 8083; do
  for _ in $(seq 60); do curl -sf "localhost:$port/ready" >/dev/null && continue 2; sleep 2; done
  fail "service on :$port not ready, see $OUT"
done

py replay.py run "${SELECT[@]}" --run "$RUN" --workers "$WORKERS" --out "$OUT/run.jsonl" \
  --mint "'$PWD/eval/.venv/bin/python' '$PWD/eval/mint.py' {tenant}"
py collect.py "$OUT/run.jsonl" --out "$OUT/collected.json"
if [ -n "$SHARD" ]; then
  echo "shard $SHARD collected, score all of them with: eval/merge.sh OUT_DIR <each shard's collected.json>"
else
  bash eval/merge.sh "$OUT" "$OUT/collected.json"
fi
echo "results in $OUT"
