#!/usr/bin/env bash
# Benchmark run on a fresh stack: SPLIT, SPEED, WORKERS and DATASETS come from the environment.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

SPLIT="${SPLIT:-ci}"
SPEED="${SPEED:-10}"
WORKERS="${WORKERS:-2}"
RUN="${RUN:-$(date +%Y%m%d%H%M%S)}"
OUT="$PWD/eval/results/$SPLIT-$RUN"
COMPOSE="docker compose -f infrastructure/docker/docker-compose.yml"
read -ra SELECT <<<"--split $SPLIT ${DATASETS:+--datasets $DATASETS}"
export TRAYA_AUTH_SECRET="$(head -c 32 /dev/urandom | base64 | tr -d '=+/')"
export EVAL_DATA="${EVAL_DATA:-$HOME/.cache/traya-eval}"

fail() { echo "eval: $*" >&2; exit 1; }

# the run needs empty stores and deletes them afterwards, so never take over a stack somebody is using
[ -z "$($COMPOSE ps -aq)" ] || fail "a traya stack already exists, remove it with 'make down' first"

mkdir -p "$OUT"
PIDS=()
cleanup() {
  [ ${#PIDS[@]} -eq 0 ] || kill "${PIDS[@]}" 2>/dev/null || true
  $COMPOSE down -v >/dev/null 2>&1 || true
}
trap cleanup EXIT

[ -d eval/.venv ] || python3 -m venv eval/.venv
eval/.venv/bin/pip install -q -r eval/requirements.txt
py() { eval/.venv/bin/python "eval/$1" "${@:2}"; }

read -ra NEEDED <<<"$(eval/.venv/bin/python - "$SPLIT" ${DATASETS:-} <<'PY'
import json, sys
cases = json.load(open("eval/splits.json"))[sys.argv[1]]
print(*sorted({c.split("/")[0] for c in cases} & set(sys.argv[2:] or [c.split("/")[0] for c in cases])))
PY
)"
py dataset.py "${NEEDED[@]}"

./gradlew -q bootJar
$COMPOSE up -d --wait kafka schema-registry clickhouse postgres redis
$COMPOSE run --rm --no-deps kafka-init
$COMPOSE run --rm --no-deps clickhouse-init
$COMPOSE run --rm --no-deps flyway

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
  --mint "$PWD/eval/.venv/bin/python $PWD/eval/mint.py {tenant}"
py collect.py "$OUT/run.jsonl" --out "$OUT/collected.json"
py score.py "$OUT/collected.json" --out "$OUT/results.json"
py baselines.py "${SELECT[@]}" --collected "$OUT/collected.json" --out "$OUT/baselines.json"
echo "results in $OUT"
