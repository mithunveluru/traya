#!/usr/bin/env bash
# Runs one scenario N times on a stack that is already up and prints a pass
# count. Each run gets its own tenant, because intelligence keeps detector and
# graph state in memory that no store cleanup can reach.
#
# The gateway must accept token scenario-<i> for tenant tnt_scenario_<i>; boot it
# with TRAYA_INGEST_TOKENS="$(repeat.sh --tokens N)".
# Args: <scenario-script> <runs> [log-dir]
set -euo pipefail

if [ "${1:-}" = --tokens ]; then
  seq 1 "$2" | sed 's/.*/scenario-&=tnt_scenario_&/' | paste -sd,
  exit
fi

scenario="$1" runs="$2" logs="${3:-/tmp/traya-scenario-logs}"
[[ "$runs" =~ ^[1-9][0-9]*$ ]] || { echo "runs must be a positive number, got '$runs'" >&2; exit 2; }

mkdir -p "$logs"
: >"$logs/summary.txt"
right=0 wrong=0 broken=0
for i in $(seq 1 "$runs"); do
  echo "════ run $i of $runs ════"
  mkdir -p "$logs/run-$i"
  status=0
  TRAYA_TENANT="tnt_scenario_$i" TRAYA_INGEST_TOKEN="scenario-$i" SCENARIO_LOGS="$logs/run-$i" \
    bash "$scenario" 2>&1 | tee "$logs/run-$i/scenario.log" || status=$?
  case "$status" in
    0) right=$((right + 1)) result="right diagnosis" ;;
    1) wrong=$((wrong + 1)) result="wrong or missing diagnosis" ;;
    *) broken=$((broken + 1)) result="broke before a verdict (exit $status)" ;;
  esac
  # written as it happens, so a job that times out still shows the finished runs
  echo "run $i: $result" >>"$logs/summary.txt"
done

echo "$right of $runs right, $wrong wrong or missing, $broken broke before a verdict" >>"$logs/summary.txt"
cat "$logs/summary.txt"
[ "$right" -eq "$runs" ]
