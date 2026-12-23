# eval

## Purpose

Measures detection and root-cause ranking on recorded public telemetry, through the real pipeline.

## Ownership

- `run.sh` runs one split or shard on its own stack; `merge.sh` scores collected files
- RCAEval download, `checksums.json` and parsing, the development and held-out split, OTLP conversion, replay, collection, scoring, baselines

## Local Contracts

- `splits.json` is frozen. Changing the salt or the rule after a result exists invalidates every held-out number
- Held-out cases run only at phase gates; never print, plot or debug on them otherwise
- Telemetry carries no fault name, injection time or case id, and neither do tenant ids
- Metric names describe the quantity. Do not rename one to suit a detection rule
- Values are never invented, filled or resampled on the way to the gateway
- Services and replay share `TRAYA_CLOCK_REAL_START_MS`, `TRAYA_CLOCK_SIM_START_MS` and `TRAYA_CLOCK_SPEED`
- Stored incident times must come from that clock; `collect.py` refuses wall-clock ones
- Clock speed is applied inside the services; the harness never divides their intervals
- Scoring rules are fixed in `README.md`; changing one after a result exists needs that result rerun
- Invalid cases are listed with reasons; scores are published both without them and counting them as wrong
- Only a 429 is resent. Resending anything else can duplicate detector samples
- Traya's own failures and slowness never make a case invalid
- What the pipeline watch cannot see is a breach: no counter, topic or sample defaults to zero or to fine
- Files are merged only when made the same way; never loosen the checks in `score.merge` to combine runs
- `run.sh` removes only a stack it started itself
- Data comes from the revision pinned in `dataset.py`. A new revision needs a new `checksums.json` and makes earlier results incomparable
- Downloads are untrusted: checked against `checksums.json` when fetched, not again from the cache, then read only as Parquet or an integer
- Logs in this copy are damaged (whole-second times, cut messages). No scored logic may read them; get the original logs first
- Cases in `dataset.UNAVAILABLE` are missing, never guessed
- Only 429 and 5xx from the data host are retried, after the time it names. A refusal is final: do not work around it

## Work Guidance

- Scoring stays pure; files, processes and Docker belong in the scripts around it
- After changing a baseline, compare with upstream through `tests/upstream.py`
- Keep the README mapping table equal to `METRIC_NAMES`

## Verification

- `pytest` in this directory. It downloads the `ci` cases; without a network those tests skip locally and fail in CI

## Child DOX Index

None
