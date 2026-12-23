#!/usr/bin/env bash
# Scores collected runs, all shards of one split together: merge.sh OUT_DIR COLLECTED...
set -euo pipefail
[ $# -ge 2 ] || { echo "usage: merge.sh OUT_DIR COLLECTED..." >&2; exit 2; }
EVAL="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$1"
shift

[ -d "$EVAL/.venv" ] || python3 -m venv "$EVAL/.venv"
"$EVAL/.venv/bin/pip" install -q -r "$EVAL/requirements.txt"
mkdir -p "$OUT"
"$EVAL/.venv/bin/python" "$EVAL/score.py" "$@" --out "$OUT/results.json"
"$EVAL/.venv/bin/python" "$EVAL/baselines.py" --collected "$@" --out "$OUT/baselines.json"
