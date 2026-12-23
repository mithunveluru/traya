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


def evaluate(case_ids: list[str], detected: dict[str, float | None] | None = None) -> dict:
    """`detected` maps a case to its detection offset; a case without one was missed and counts as wrong."""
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
    return {
        name: score.by_dataset(outcomes, lambda group: score.rca([(o, chosen[o.case_id]) for o in group]))
        for name, chosen in rankings.items()
    }


def valid_detections(collected: dict) -> dict[str, float | None]:
    """The cases Traya is scored on, each with its detection offset or None."""
    found = {c["case_id"]: score.outcome_of(c).detection for c in collected["cases"] if not c["reasons"]}
    return {case_id: incident and incident.detected_s for case_id, incident in found.items()}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    add_selection(parser)
    parser.add_argument("--collected", help="collect.py output: score only the cases valid in it")
    parser.add_argument("--detected", action="store_true", help="use the detection times in --collected")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    if args.detected and not args.collected:
        parser.error("--detected needs --collected")
    cases, detections = select(args), None
    if args.collected:
        with open(args.collected) as f:
            detections = valid_detections(json.load(f))
        cases = [c for c in cases if c in detections]
    results = {
        "dataset_version": dataset.VERSION,
        "commit": commit(),
        "fault_time": "detected" if args.detected else "true",
        **score.completeness(args.split, cases),
        "baselines": evaluate(cases, detections if args.detected else None),
    }
    with open(args.out, "w") as f:
        json.dump(results, f, indent=1)
    print({k: results[k] for k in ("split", "partial", "missing_cases", "fault_time")})
    for name, result in results["baselines"].items():
        for group, scores in {"overall": result["overall"], **result["datasets"]}.items():
            for level, values in scores.items():
                print(name, group, level, {k: (v["value"], v["ci95"]) for k, v in values.items()}, "n", values["ac@1"]["n"])
