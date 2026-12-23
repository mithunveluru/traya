# Progress

Phase: 1, evaluation harness. Phase 0 is done except for its two live checks.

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

## Phase 1 so far

- `intelligence` reads time from an injectable clock, so recorded cases can replay faster than real time
- `make eval` replays RCAEval through the real gateway and scores the result. It has not yet run against a live stack
- 375 development and 360 held-out cases, split by system, service and fault
- Cases come from the authors' Hugging Face copy, fetched per shard, because Zenodo refuses GitHub's runners. Its logs are damaged and three held-out cases are unavailable, see D8

Service-level accuracy of the baselines, told the true fault time, on 256 of 375 development cases (RE1 all, RE2 and RE3 Sock Shop):

| Method | AC@1 | AC@3 | Avg@5 |
|---|---|---|---|
| highest anomaly score | .652 | .898 | .856 |
| BARO | .555 | .910 | .842 |
| N-Sigma | .660 | .875 | .839 |

There are no Traya scores yet.

Held-out exposure: before the split existed, the first rows of four cases now held out were printed while learning the file formats, and for `RE3-SS/carts_f1` the root-cause log line. No held-out case has been scored.

## Not covered by a test

- The clock used to expire old traces and graph edges. Compare edges between a real-time and an accelerated run before trusting a speed

## Next

- Record the FluxLimit pass rate and run `chaos`
- First `ci` benchmark run, then agreement between speed 1 and the chosen speed on a few cases
- Publish development scores before any logic change

## Blockers

- Pushing workflow files needs a GitHub login with the `workflow` scope
- `chaos` and `integration-scenarios` were disabled by GitHub after 60 days without activity
