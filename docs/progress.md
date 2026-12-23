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
| FluxLimit scenario pass rate | not measured; the scenario now runs on the public code but not yet against the full stack |

The integration workflow never set `TRAYA_AUTH_SECRET`, so `intelligence` exited at boot. In the two failed runs checked, the scenario step was skipped. Booting the jar without the variable reproduces the failure.

Fixing that was not enough. The workflow cloned the public FluxLimit, whose example sends no telemetry and has Redis switched off, and the instrumentation the scenario relied on was never published. The scenario now runs the public example with its Redis module and the stock OpenTelemetry Java agent, see D9.

`ci` also broke on current runners, because Docker 29 refuses the old Testcontainers client. See D7.

## Known gaps

- The current engine is expected to miss the FluxLimit fault: default agent metrics arrive once a minute, detection needs 10 samples and ignores spans, and failed Redis calls are credited to `fluxlimit`. Details in `docs/reference-integrations.md`

## Next

- Dispatch `integration-scenarios` with several runs and record the pass rate
- Phase 1: replay clock, RCAEval converter, scoring, first published numbers

## Blockers

- `chaos` and `integration-scenarios` have to be enabled again before they can run
