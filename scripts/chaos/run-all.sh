#!/usr/bin/env bash
# The chaos / resilience suite (issue #15). Runs the live-stack proofs that
# need real container failures; the remaining guarantees are asserted by the
# Testcontainers integration tests (see docs/chaos-suite.md) and the FluxLimit
# scenario. Exits non-zero if any check fails.
set -euo pipefail
HERE="$(dirname "${BASH_SOURCE[0]}")"

echo "════ Traya chaos suite ════"

echo; echo "── gateway load-shedding ──"
bash "$HERE/gateway-loadshed.sh"

echo; echo "── store-outage replay (no data loss) ──"
bash "$HERE/store-outage.sh"

echo
printf '\033[32m✓ chaos suite passed\033[0m\n'
echo "Also covered — Redis slowdown survival + correct RCA: scripts/scenarios/fluxlimit-redis-slowdown.sh"
echo "Also covered — ClickHouse-outage pause/replay, DLQ, dedup, graph decay: gradle integration tests"
