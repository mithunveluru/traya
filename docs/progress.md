# Progress

Phase: 1, evaluation harness. Phase 0 is done.

## Baseline

| Check | Result |
|---|---|
| `make build` | pass, 131 backend tests, 0 failed, 0 skipped, 16 min on one worker |
| `pnpm lint`, dashboard tests, dashboard build | pass, 8 tests |
| `ci` workflow | green on `9d716ed` |
| `chaos` workflow | 6 of its last 8 weekly runs passed; passed again on 2026-12-23 |
| `integration-scenarios` workflow | failed in all 9 weekly runs on record, and the two checked never started the scenario; now boots and reports a verdict |
| `make up` | not run locally, disk is too small; covered by the workflows |
| FluxLimit scenario pass rate | 0 of 5 on 2026-12-23. All five ran cleanly, about 98% of requests were rejected during the fault, and Traya opened no incident |

The integration workflow never set `TRAYA_AUTH_SECRET`, so `intelligence` exited at boot. In the two failed runs checked, the scenario step was skipped. Booting the jar without the variable reproduces the failure.

Fixing that was not enough. The workflow cloned the public FluxLimit, whose example sends no telemetry and has Redis switched off, and the instrumentation the scenario relied on was never published. The scenario now runs the public example with its Redis module and the stock OpenTelemetry Java agent, see D9.

`ci` also broke on current runners, because Docker 29 refuses the old Testcontainers client. See D7.

## Known gaps

- The current engine is expected to miss the FluxLimit fault: default agent metrics arrive once a minute, detection needs 10 samples and ignores spans, and failed Redis calls are credited to `fluxlimit`. Details in `docs/reference-integrations.md`

## Phase 1 results

`rca-1.0.0` on all 375 development cases, commit `cbb4a43`, speed 10, 16 fresh stacks, GitHub run 51352825671. Raw files are in `docs/results/rca-1.0.0-development`. Shard 12 failed on a dependency download before any case ran and was run again.

Rerun with the `benchmark development` label on a pull request. On one machine, run `SPLIT=development SHARD=i/16 make eval` for each `i` and score them with `eval/merge.sh`.

13 cases are left out because the replay could not keep up, 12 of them RE2 Train Ticket. Counting them as wrong moves the ranking scores by about one point.

| Measure | Result |
|---|---|
| Faults with an incident after injection | 360 of 362 |
| The same within a window as long as the healthy one below | 358 of 362 |
| Healthy windows before the fault that also raised an incident | 296 of 362, 82% |
| False alarms in healthy periods | 3,225 in 51.4 hours, 63 an hour |
| Time to detect | median 135 s |
| Right service first, first analysis | 121 of 362, 33% (95% interval 29 to 38) |
| Label "High" on the first analysis | right in 87 of 169, 51% |

Detection says little while healthy periods raise almost as many alarms.

### Told the fault time

Right service first, when Traya is given the true fault time and the entry service as the symptom:

| Cases | Traya | Highest anomaly score | N-Sigma | BARO |
|---|---|---|---|---|
| Dependency graph around the entry service (Online Boutique with traces) | 41 of 59, 69% | 54, 92% | 49, 83% | 13, 22% |
| No usable graph | 6 of 289, 2% | 186, 64% | 194, 67% | 162, 56% |
| All | 47 of 348, 14% | 240, 69% | 243, 70% | 175, 50% |

The two rows measure different things. Traya only considers services within two hops of the symptom in the graph it builds from traces. In 289 cases there are no traces, or none from the entry service, so it can only blame the entry service, which was at fault in 6. The other methods rank every service. Needing traces is a real limit of Traya, but the total should not be read as its ranking ability; the first row is closer to that, and Traya is behind there too.

Traya gave no answer in 212 of the 348. Besides the missing graph, the engine starts looking 90 s before the onset it is given, because detected onsets run late. With the true onset that mixes healthy samples into the faulty window. An offline estimate puts about 90 of the empty answers down to this, and only one to three more right answers without it.

The other methods see everything after the fault, Traya two minutes. Limiting the highest anomaly score to two minutes raises it to 270 of 348, so this does not explain the gap.

The 14 RE3 Train Ticket cases have no entry latency to ask about and are not in the table.

### Speed check

The six `ci` cases ran twice at speed 10 and once in real time. All three gave 3 of 6 end to end and 2 of 6 told the fault time, with 44 to 46 false alarms. Incidents differ between speed 10 and real time about as much as between two runs at speed 10. Six cases can only show that there is no large effect. Dependency edges were not compared.

### Also seen

- One detection pass took up to 10 s with about 23 finished cases in Redis. Its cost grows with tenants times services, which is not in the audit
- An analysis failed to save because its incident was published before it was committed, which is finding 13 happening live

Held-out exposure: before the split existed, the first rows of four cases now held out were printed while learning the file formats, and for `RE3-SS/carts_f1` the root-cause log line. No held-out case has been scored.

## Next

- Phase 2, detection, starting with false alarms
