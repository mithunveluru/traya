# Evaluation on RCAEval

Replays recorded microservice faults through the real gateway and scores what Traya concludes.

## Run

`make eval` does everything below on a fresh stack and writes `eval/results/<split>-<run>/`. Set `SPLIT`, `SPEED`, `WORKERS`, `DATASETS` or `SHARD` to change it. It refuses to start while a Traya stack exists or something listens on the service ports, because it needs empty stores and deletes them afterwards.

**Shards.** Finished cases stay in Redis for two real hours and the detector reads all of them on every tick, so it slows down as cases add up. Run a large split in parts, each on its own stack, and score them together:

```bash
SHARD=1/16 SPLIT=development RUN=dev1 make eval            # and so on to 16/16, on one machine or several
eval/merge.sh eval/results/dev1 eval/results/development-dev1-shard-*/collected.json
```

A shard is every N-th case of the sorted split, so each dataset is shared out evenly by count, not by duration. `merge.sh` refuses files that share a case or differ in split, commit, dataset version, speed, batch, workers or engine version. A missing shard makes the result `partial`. `pipeline.max_tick_s` is the longest detection tick in real seconds; the detector pauses 15 simulated seconds between ticks (1.5 s at speed 10), so a tick near that means late detection.

```bash
python3 -m venv .venv && . .venv/bin/activate && pip install -r requirements.txt
pytest                                                     # fetches the six ci cases, 10 MB

python replay.py download --split ci                       # checksummed, into $EVAL_DATA
python replay.py env --split ci --run r1 --speed 20 > eval.env   # start the gateway and services with this
set -a; . ./eval.env; set +a
python replay.py run --split ci --run r1 --out run.jsonl --mint '<command that prints a JWT for {tenant}>'
python collect.py run.jsonl --out collected.json
python score.py collected.json --out results.json            # several collected files are merged
python baselines.py --collected collected.json --out baselines.json   # same valid cases
```

`EVAL_DATA` defaults to `~/.cache/traya-eval`. Every run needs a new `--run` name, which is part of each tenant id, and an empty Kafka and Redis.

The JWT for a tenant comes from `EVAL_JWT_<tenant>`, or from the last word `--mint` prints. It must outlive the run; `TokenMint` tokens last 12 hours.

**Clock.** A run starts 12 days before the wall clock, or an hour of simulated time after the previous run ended if that is later, so runs in the same ClickHouse and Postgres never overlap. `$EVAL_DATA/simulated-until-ms` remembers the end. Within 2 days of the wall clock `env` refuses: empty the stores, then delete that file. ClickHouse drops rows after 14 days.

## What is sent

Each case is replayed from the authors' Parquet copy, whose metrics are the ones the benchmark itself scores. One constant is added to every timestamp. Rows without a time and blank or non-finite cells are not sent, and nothing is interpolated.

| Column suffix | Metric (gauge) | Unit sent | Meaning |
|---|---|---|---|
| `cpu` | `container.cpu.usage` | none | rate of container CPU time; the source does not state the scale |
| `mem` | `container.memory.usage` | `By` | container memory |
| `diskio` | `container.disk.io` | none | container block I/O; scale not stated |
| `socket` | `container.sockets` | `{socket}` | open sockets |
| `load`, `workload` | `http.server.request.rate` | `{request}/s` | requests |
| `error` | `http.server.error.rate` | `{request}/s` | failed requests |
| `latency` | `http.server.request.duration` | `s` | percentile not stated; seen only in part of RE1-OB |
| `latency-50` | `http.server.request.duration.p50` | `s` | median latency |
| `latency-90` | `http.server.request.duration.p90` | `s` | 90th percentile latency |

- **Logs**: container as `service.name` and the body, at whole-second times. See [Data](#data) for what this copy lost. Text inside a body keeps its original timestamps.
- **Traces**: `startTime` and `duration` are microseconds. Ids, parents and operation names are unchanged. Status codes from 100 up are HTTP and the rest gRPC; non-zero gRPC and HTTP 400 or above become `ERROR`, blank and zero stay unset. A span is sent when it ends.
- `frontendservice` in RE2-OB spans is sent as `frontend`, the name its metrics and logs use.
- Never sent: fault name, injection time, `root_cause.txt`, derived log templates and trace series. Tenant ids are hashes because the case id names the answer.

Source rows without a time are counted per signal under `dropped_rows`.

## Valid cases

A case is invalid if any of these happened. Each reason is listed under `invalid_cases`.

- a point was rejected, a request failed, or sending fell more than 30 simulated seconds behind
- the gateway answered 503 or the connection broke. The batch is not resent, because part of it may be stored and a resend would put those samples in the detector windows twice. Only 429 is retried
- while the case ran, `stream-processor` fell more than 30 simulated seconds behind, `traya_processor_window_write_failures_total` or `traya_processor_records_dlq_total` rose, or the pipeline was not watched. These cannot be traced to one case, so every case running then is invalid
- a service restarted. Its counters begin again at zero, so every case from then on is invalid
- `stream-processor` and `intelligence-rca` did not both reach zero lag before the run closed, or the run was cut short. This invalidates all cases

`pipeline.py` watches in two ways:

- every 10 simulated seconds, over HTTP: signals accepted by the gateway against records written by `stream-processor`, per topic. Dead letters do not name their topic, so they count as consumed on every topic
- every 15 real seconds, with Kafka's own tool: offsets per partition, which shows one stuck partition behind busy ones. The final drain uses this too

Lag is the simulated age of the oldest unread record, counted from the first look, and a run refuses to start with unread records. Anything unknown counts against the run: an unreachable service, a missing counter or topic, a dead watcher, or more than three intervals without a good look. A single partition that stalls and recovers between two Kafka looks can still go unseen.

Traya's own failures, such as skipped analyses or failed detection ticks, are reported under `pipeline.reported` and do not excuse a case.

## Split

`splits.json` holds 375 development and 360 held-out cases. All runs of one system, service and fault are on one side, across RE1, RE2 and RE3. Groups go in salted-hash order to the side that is shorter on their dataset and fault type. No result was used. `ci` is six development cases. A test rebuilds the split from the case ids and the salt.

Three held-out cases, `RE3-TT/ts-route-service_f3_1/1` to `/3`, are unavailable. The copy we download renumbered the runs of that rerun batch, and its listing does not say which run is which. Loading one is an error, and a held-out run leaves them out and reports them under `missing_cases`, so it always says `partial`.

## Scores

These rules were fixed before any Traya result existed. `valid_only` leaves invalid cases out; `invalid_as_wrong` counts each as undetected and wrongly ranked. Publish both.

- **Detection**: an incident whose onset is at or after injection and which opened before the case ended.
- **False alarms per hour**: incidents with an onset before injection, even if they opened after it, over healthy time. The first 160 s of each case do not count as healthy time: 90 s window, 10 samples, 60 s for the shortest rule. Misses that had a false alarm are reported as `missed_after_false_alarm`.
- **Chance detection**: the same detection rule applied to healthy windows. Each is as long as the case's post-fault window, or as the whole healthy period where that is shorter; long periods are cut into several. `window_s` gives the lengths used next to the post-fault length. Shorter windows understate chance, so compare the rate with `detection_within_window`, which counts only detections opened within that same length after the fault.
- **RCA end to end** scores the detecting incident. No detection or no analysis is wrong. Three variants, never quoted without their name:
  - `first_analysis`: the primary result, confidence label included. One made more than 60 simulated seconds after detection counts as no analysis: that is Traya being slow, so the case is wrong, not invalid. `first_analysis_delay` gives the number too late, the p90 and the maximum
  - `latest_within_120s`: the latest analysis up to 120 simulated seconds after detection
  - `last_overall`: the last one, with its median age. It has seen more data than an operator would have waited for
- **RCA given fault time**: 120 simulated seconds after injection, during the replay, `given.py` calls `/api/v1/correlate` with the true injection time. The symptom is the entry service's latency, as in the benchmark's `sli.py`: `frontend`, `front-end` or `ts-ui-dashboard`. Failed, empty and missing answers are wrong and counted under `answers`, and an answer that arrives later than 150 simulated seconds after the fault has failed. RE3-TT records no latency for its entry service (checked on the 14 development cases); upstream has no SLI there either. Such cases are `no_symptom`: counted, but not part of this score. In a few RE3-SS cases the entry service is the true cause; `symptom_not_true_service` leaves those out.
- **AC@k, Avg@5**: the benchmark's definitions. For services, a list collapses to first appearances and `-db` counts as its service. Indicator lists are scored as they are, repeats included. Both latency percentiles are the `latency` indicator. Traya and `highest_z` see p50 and p90, so one service's latency can take two places and push the right indicator down; `baro` and `n_sigma` drop p50 as upstream does. Their indicator scores are therefore favoured slightly. RE1 has no disk metric, so its disk faults are scored against latency.
- **Confidence labels**: how often the first service is right, per label.
- Intervals are 95 percent: Wilson for proportions, bootstrap for Avg@5. They treat runs as independent. Repeated runs of a fault are not, so the real uncertainty is wider.
- A result that does not cover its whole split says `partial` and how many cases are missing.

## Baselines

- `highest_z`: largest absolute z-score after the fault, against everything before it. Series that are constant before the fault are skipped.
- `baro`, `n_sigma`: reimplemented without pandas from RCAEval commit `3c3e25f3f50a511beb777117b63ead4acb8fdf5a`. Tests compare them with rankings from upstream code. One known difference: upstream forward-fills missing times and so keeps rows that have none; here they are dropped, as they are for Traya.
- `baselines_where_traya_was_asked` leaves out the `no_symptom` cases. Compare that block with RCA given fault time, and `baselines` with RCA end to end.
- By default they get the true fault time. With `--detected` they get Traya's detection time, so the first part of the fault lies in their "before" window and weakens them. Do not read that gap as Traya's advantage.

## What this cannot show

- Metrics are pre-aggregated 1 Hz gauges. Counters, resets, temporality, histograms and per-attribute series are never exercised.
- RE1 and all of Sock Shop have no spans (the original RE3-SS trace files are header-only), so Traya gets no dependency graph there. RE2 Train Ticket has spans but none from the entry service, with the same effect. Without a graph Traya only considers the entry service when given the fault time, so compare that score with the baselines per dataset.
- Baselines see everything after the fault, while Traya is asked after 120 s.
- There are no deploys or other change events.
- Faults are injected into three demo systems under synthetic load. They are not production incidents.
- Each case has one fault and 6 to 35 healthy minutes, so false-alarm rates rest on short stretches.

## Data

RCAEval by Luan Pham and others, from the authors' [Hugging Face copy](https://huggingface.co/datasets/phamquiluan/RCAEval) at revision `8b6c06a7a15bcecdbf70b611a13b789c5925dc17`. That page gives the licence as MIT; the original record, [Zenodo 14590730](https://doi.org/10.5281/zenodo.14590730), gives CC BY 4.0. We credit the author under both.

Only the files a run needs are fetched, one case at a time. `checksums.json` pins the size and checksum of each: SHA-256, or the git blob SHA-1 for `inject_time.txt`, which the host lists without a SHA-256. `python dataset.py` rebuilds it from the listing.

The copy is not the same as the Zenodo originals. We compared 258 development cases: all of RE1-OB, RE1-SS, RE1-TT, RE2-SS and RE3-SS, and the two RE3-OB cases in `ci`.

- **Metrics, injection times and baseline ranks** are identical. In two RE1 cases the copy leaves out about 110 metric rows that had no time; they were never sent, but `dropped_rows` no longer counts them.
- **Traces** were compared on the two RE3-OB cases only, and what is sent is identical.
- **Logs** differ in all 63 cases that have them. Times are rounded to whole seconds, so a line can be half a second early or late and on the other side of the injection. About 250,000 of 5 million messages lost their last character. Columns such as `level` and `req_path` are gone; they were empty or absent in the cases compared.

Not compared: RE2-OB, RE2-TT, RE3-TT, the other 13 development cases of RE3-OB, and every held-out case. Nothing that is scored reads logs.

Baselines derive from [RCAEval code](https://github.com/phamquiluan/RCAEval), MIT.
