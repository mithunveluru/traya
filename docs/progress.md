# Progress

Phase: 0, baseline. Work happens in a worktree cut from `9d716ed`.

## Baseline

| Check | Result |
|---|---|
| `make build` | pass, 131 backend tests, 0 failed, 0 skipped, 16 min on one worker |
| `pnpm lint`, dashboard tests, dashboard build | pass, 8 tests |
| `ci` workflow | green on `9d716ed` |
| `chaos` workflow | 6 of the last 8 weekly runs passed |
| `integration-scenarios` workflow | failed in all 9 weekly runs on record |
| `make up` | not run locally, disk is too small; covered by the workflows |
| FluxLimit scenario pass rate | pending |

The integration workflow never set `TRAYA_AUTH_SECRET`, so `intelligence` exited at boot. In the two failed runs checked, the scenario step was skipped. Booting the jar without the variable reproduces the failure.

## Known gaps

- The FluxLimit example contains a `TrayaTelemetry` class and hand-made gauges, so it does not show that Traya works without specific instrumentation

## Next

- Record the FluxLimit pass rate over repeated runs
- Phase 1: replay clock, RCAEval converter, scoring, first published numbers

## Blockers

None for phases 0 to 3
