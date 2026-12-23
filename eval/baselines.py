"""Reference rankers for the cases Traya is scored on, told the true fault time or the detected one.

baro and n_sigma follow RCAEval at 3c3e25f3f50a511beb777117b63ead4acb8fdf5a: RCAEval/e2e/baro.py,
nsigma in RCAEval/e2e/__init__.py, and the windowing in main.py. Upstream needs pandas and
scikit-learn; tests/test_baselines.py checks these versions against rankings it produced.
"""

import argparse
import json

import numpy as np

import dataset
import score
from convert import describe
from dataset import Metrics
from replay import add_selection, commit, select

WINDOW = 600  # samples either side of the fault, main.py --length 20
EPS = np.finfo(float).eps


def highest_z(metrics: Metrics, at: float) -> score.Ranking:
    """The trivial baseline: sort the converted series by their largest |z| after `at`."""
    scored = []
    for i, column in enumerate(metrics.columns):
        present = np.isfinite(metrics.values[:, i])
        times, values = metrics.times[present], metrics.values[present, i]
        before, after = values[times < at], values[times >= at]
        # constant before the fault means no z-score; std() of a constant is not always exactly 0
        if len(before) and len(after) and before.min() != before.max():
            service, name, _ = describe(column)
            z = np.abs(after - before.mean()).max() / before.std()
            scored.append((z, (service, score.INDICATORS[name])))
    return [entry for _, entry in sorted(scored, key=lambda s: s[0], reverse=True)]


def baro(metrics: Metrics, at: float) -> score.Ranking:
    def robust(a):
        low, middle, high = np.percentile(a, [25, 50, 75])
        # RobustScaler treats a near-zero range as 1
        return middle, high - low if high - low >= 10 * EPS else 1.0

    return _scaled_max(metrics, at, robust)


def n_sigma(metrics: Metrics, at: float) -> score.Ranking:
    def standard(a):
        mean, variance = a.mean(), a.var()
        # StandardScaler's test for a constant feature
        constant = variance <= len(a) * EPS * variance + (len(a) * mean * EPS) ** 2
        return mean, 1.0 if constant else np.sqrt(variance)

    return _scaled_max(metrics, at, standard)


def _scaled_max(metrics: Metrics, at: float, centre_and_scale) -> score.Ranking:
    kept = [i for i, column in enumerate(metrics.columns) if not column.endswith("_latency-50")]
    values = _forward_fill(np.where(np.isfinite(metrics.values), metrics.values, np.nan)[:, kept])
    before, after = values[metrics.times < at][-WINDOW:], values[metrics.times >= at][:WINDOW]
    scored = []
    for i, column in enumerate(metrics.columns[k] for k in kept):
        a, b = before[:, i], after[:, i]
        if len(a) == 0 or len(b) == 0 or (a == a[0]).all() or (b == b[0]).all():
            continue
        service, indicator = column.replace("_latency-90", "_latency").split("_")
        if indicator == "mem":
            a, b = a / 1e6, b / 1e6
        centre, scale = centre_and_scale(a)
        scored.append((((b - centre) / scale).max(), (service, indicator)))
    # stable, so ties keep column order as upstream
    return [entry for _, entry in sorted(scored, key=lambda s: s[0], reverse=True)]


def _forward_fill(values: np.ndarray) -> np.ndarray:
    present = np.isfinite(values)
    last = np.maximum.accumulate(np.where(present, np.arange(len(values))[:, None], 0), axis=0)
    return np.nan_to_num(np.take_along_axis(values, last, axis=0), nan=0.0)


BASELINES = {"highest_z": highest_z, "baro": baro, "n_sigma": n_sigma}


def rank(case_ids: list[str], detected: dict[str, float | None] | None = None):
    """The cases' truth, and each baseline's ranking per case.

    `detected` maps a case to its detection offset; a case without one was missed and counts as wrong.
    """
    rankings = {name: {} for name in BASELINES}
    outcomes = []
    for case_id in case_ids:
        case = dataset.load(case_id)
        metrics = case.metrics()
        outcome = score.truth(case, metrics)
        offset = outcome.inject_s if detected is None else detected[case_id]
        outcomes.append(outcome)
        for name, ranker in BASELINES.items():
            rankings[name][case_id] = [] if offset is None else ranker(metrics, metrics.times[0] + offset)
    return outcomes, rankings


def scores(outcomes: list[score.Outcome], rankings: dict) -> dict | None:
    if not outcomes:
        return None
    return {
        name: score.by_dataset(outcomes, lambda group: score.rca([(o, chosen[o.case_id]) for o in group]))
        for name, chosen in rankings.items()
    }


def blocks(case_ids: list[str], traya: dict[str, score.Outcome] | None, detected: bool) -> dict:
    """Two sets of scores: all cases, and those that Traya's score at the true fault time is made of."""
    outcomes, rankings = rank(case_ids, detection_times(traya) if detected else None)
    result = {"baselines": scores(outcomes, rankings)}
    if traya and not detected:
        asked = [o for o in outcomes if traya[o.case_id].given_status != "no_symptom"]
        result["baselines_where_traya_was_asked"] = scores(asked, rankings)
    return result


def valid_outcomes(collected: dict) -> dict[str, score.Outcome]:
    return {c["case_id"]: score.outcome_of(c) for c in collected["cases"] if not c["reasons"]}


def detection_times(outcomes: dict[str, score.Outcome]) -> dict[str, float | None]:
    return {case_id: o.detection and o.detection.detected_s for case_id, o in outcomes.items()}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    add_selection(parser, split_required=False)
    parser.add_argument("--collected", nargs="+", help="collect.py output, one per shard: score only its valid cases")
    parser.add_argument("--detected", action="store_true", help="use the detection times in --collected")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    traya = None
    if args.collected:
        collected = score.read_collected(args.collected)
        if args.split not in (None, collected["run"]["split"]):
            parser.error(f"--collected holds the {collected['run']['split']} split")
        args.split = collected["run"]["split"]
        traya = valid_outcomes(collected)
    elif args.detected or not args.split:
        parser.error("needs --collected" if args.detected else "needs --split or --collected")
    cases = [c for c in select(args) if traya is None or c in traya]
    dataset.download(cases, dataset.SCORING_FILES)
    results = {
        "dataset_version": dataset.VERSION,
        "commit": commit(),
        "fault_time": "detected" if args.detected else "true",
        **score.completeness(args.split, cases),
        **blocks(cases, traya, args.detected),
    }
    with open(args.out, "w") as f:
        json.dump(results, f, indent=1)
    print({k: results[k] for k in ("split", "partial", "missing_cases", "fault_time")})
    for block in ("baselines", "baselines_where_traya_was_asked"):
        for name, result in (results.get(block) or {}).items():
            for group, levels in {"overall": result["overall"], **result["datasets"]}.items():
                for level, values in levels.items():
                    shown = {k: (v["value"], v["ci95"]) for k, v in values.items()}
                    print(block, name, group, level, shown, "n", values["ac@1"]["n"])
