# Progress

Phase: 1, evaluation harness. Phase 0 is done except for its two live checks.

## Baseline

| Check | Result |
|---|---|
| `make build` | pass, 131 backend tests, 0 failed, 0 skipped, 16 min on one worker |
| `pnpm lint`, dashboard tests, dashboard build | pass, 8 tests |
| `ci` workflow | green on `9d716ed` |
| `chaos` workflow | 6 of its last 8 runs passed, passed again on 2026-12-23 |
| `integration-scenarios` workflow | failed in all 9 runs on record, disabled by GitHub since 2026-09-21 |
| `make up` | not run locally, disk is too small; covered by the workflows |
| FluxLimit scenario pass rate | not measured; the scenario now runs on the public code but not yet against the full stack |

The integration workflow never set `TRAYA_AUTH_SECRET`, so `intelligence` exited at boot. In the two failed runs checked, the scenario step was skipped. Booting the jar without the variable reproduces the failure.

Fixing that was not enough. The workflow cloned the public FluxLimit, whose example sends no telemetry and has Redis switched off, and the instrumentation the scenario relied on was never published. The scenario now runs the public example with its Redis module and the stock OpenTelemetry Java agent, see D9.

`ci` also broke on current runners, because Docker 29 refuses the old Testcontainers client. See D7.

## Known gaps

- The current engine is expected to miss the FluxLimit fault: default agent metrics arrive once a minute, detection needs 10 samples and ignores spans, and failed Redis calls are credited to `fluxlimit`. Details in `docs/reference-integrations.md`

## Phase 1 results

`rca-1.0.0` on all 375 development cases, commit `cbb4a43`, speed 10, 16 fresh stacks. Raw files are in `docs/results/rca-1.0.0-development`. Rerun with the `benchmark development` label on a pull request, or `SPLIT=development make eval` on one machine.

13 cases are left out because the replay could not keep up, 12 of them RE2 Train Ticket. Counting them as wrong moves the ranking scores by about one point.

| Measure | Result |
|---|---|
| Faults with an incident after injection | 360 of 362 |
| Same check on an equally placed moment before the fault | 296 of 362, 82% |
| False alarms in healthy periods | 3,225 in 51.4 hours, 63 an hour |
| Time to detect | median 135 s |
| Right service first, first analysis | 121 of 362, 33% (95% interval 29 to 38) |
| Right service first, told the fault time | 47 of 348, 14% (10 to 18) |

Detection says little while healthy periods raise almost as many alarms. Told the fault time, on the same 348 cases:

| Method | Right service first |
|---|---|
| N-Sigma | 243, 70% |
| Highest anomaly score | 240, 69% |
| BARO | 175, 50% |
| Traya | 47, 14% |

Traya gave no answer in 212 of those 348. The 14 RE3 Train Ticket cases have no entry latency to ask about.

Traya is far worse than the trivial baseline. That is the starting point for phases 2 and 3.

### Speed check

The six `ci` cases ran twice at speed 10 and once in real time. All three gave 3 of 6 end to end and 2 of 6 told the fault time, with 44 to 46 false alarms. Incidents differ between speed 10 and real time about as much as between two runs at speed 10. Six cases can only show that there is no large effect. Dependency edges were not compared.

### Also seen

- One detection pass took up to 10 s with about 23 finished cases in Redis. Its cost grows with tenants times services, which is not in the audit
- An analysis failed to save because its incident was published before it was committed, which is finding 13 happening live

Held-out exposure: before the split existed, the first rows of four cases now held out were printed while learning the file formats, and for `RE3-SS/carts_f1` the root-cause log line. No held-out case has been scored.

## Next

- Record the FluxLimit pass rate over five runs
- Phase 2, detection, starting with false alarms
