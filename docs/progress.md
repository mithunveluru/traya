# Progress

Phase: 0, baseline. Work happens in a worktree cut from `9d716ed`.

## Baseline

| Check | Result |
|---|---|
| `make build` | pass, 131 backend tests, 0 failed, 0 skipped, 16 min on one worker |
| `pnpm lint`, dashboard tests, dashboard build | pass, 8 tests |
| `ci` workflow | green on `9d716ed` |
| `chaos` workflow | 6 of its last 8 runs passed, disabled by GitHub since 2026-09-21 |
| `integration-scenarios` workflow | failed in all 9 runs on record, disabled by GitHub since 2026-09-21 |
| `make up` | not run locally, disk is too small; covered by the workflows |
| FluxLimit scenario pass rate | none; it cannot pass from the public repository, see below |

The integration workflow never set `TRAYA_AUTH_SECRET`, so `intelligence` exited at boot. In the two failed runs checked, the scenario step was skipped. Booting the jar without the variable reproduces the failure.

Fixing that is not enough. The workflow clones the public FluxLimit, whose example sends no telemetry and has Redis switched off, so Traya has nothing to diagnose. The instrumentation the scenario relies on was never published.

`ci` also broke on current runners, because Docker 29 refuses the old Testcontainers client. See D7.

## Known gaps

- The unpublished FluxLimit instrumentation is a `TrayaTelemetry` class with hand-made gauges, so even a passing run would not show that Traya works with a standard setup
- Scenario cleanup never deletes `incident_series`, so deleting incidents that have rows there fails and the error is hidden

## Next

- Run the FluxLimit scenario on its public code with the standard OpenTelemetry Java agent and record the pass rate
- Phase 1: replay clock, RCAEval converter, scoring, first published numbers

## Blockers

- `chaos` and `integration-scenarios` have to be enabled again before they can run
