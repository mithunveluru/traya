"""Scores replayed cases. Pure functions; the script at the bottom only reads and writes files."""

import argparse
import json
import math
from collections import Counter, defaultdict
from dataclasses import dataclass, field, replace

import numpy as np

import dataset
import split
from convert import METRIC_NAMES
from given import ENTRY
from replay import commit

# 90 s recent window, ten 1 Hz baseline samples, then the shortest rule's 60 s: nothing can fire earlier
WARMUP_S = 160
SETTLED_S = 120
# a first analysis later than this after detection is no help to an operator: wrong, not invalid
FIRST_WITHIN_S = 60
# latency percentiles are one indicator, as in the benchmark
INDICATORS = {name: suffix.split("-")[0] for suffix, (name, _) in METRIC_NAMES.items()}

Ranking = list[tuple[str, str | None]]  # (service, indicator), best first


@dataclass
class Analysis:
    at_s: float
    ranking: Ranking
    label: str


@dataclass
class Incident:
    onset_s: float
    detected_s: float
    analyses: list[Analysis] = field(default_factory=list)  # oldest first


@dataclass
class Outcome:
    """One case; times are seconds since its first sample."""

    case_id: str
    service: str
    indicator: str | None
    inject_s: float
    duration_s: float
    incidents: list[Incident] = field(default_factory=list)
    given: Ranking = field(default_factory=list)  # ranking when told the true fault time
    given_status: str = "missing"
    reasons: list[str] = field(default_factory=list)  # why it is invalid

    @property
    def detection(self) -> Incident | None:
        """The first incident that began and was opened between injection and the end of the case."""
        return opened_in(self.incidents, self.inject_s, self.duration_s)

    @property
    def false_alarms(self) -> list[Incident]:
        """Everything that began before the fault, even if it was opened after."""
        return [i for i in self.incidents if i.onset_s < self.inject_s]

    @property
    def symptom_is_true_service(self) -> bool:
        return self.service == ENTRY[self.case_id.split("/")[0].split("-")[1]]


def opened_in(incidents: list[Incident], start: float, end: float) -> Incident | None:
    hits = [i for i in incidents if i.onset_s >= start and i.detected_s <= end]
    return min(hits, key=lambda i: i.detected_s, default=None)


# which analysis of the detecting incident to score; the first is the primary result
ANALYSES = {
    "first_analysis": lambda i: next((a for a in i.analyses[:1] if a.at_s <= i.detected_s + FIRST_WITHIN_S), None),
    "latest_within_120s": lambda i: max(
        (a for a in i.analyses if a.at_s <= i.detected_s + SETTLED_S), key=lambda a: a.at_s, default=None
    ),
    "last_overall": lambda i: i.analyses[-1] if i.analyses else None,
}


def wilson(hits: int, n: int, z: float = 1.959964) -> list[float] | None:
    if n == 0:
        return None
    p = hits / n
    centre = p + z * z / (2 * n)
    spread = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n))
    scale = 1 + z * z / n
    return [round(max(0.0, (centre - spread) / scale), 4), round(min(1.0, (centre + spread) / scale), 4)]


def proportion(hits: int, n: int) -> dict:
    return {"value": round(hits / n, 4) if n else None, "hits": hits, "n": n, "ci95": wilson(hits, n)}


def to_service(name: str) -> str:
    """Same as to_service in RCAEval/benchmark/scoring.py: a database counts as its service."""
    return name.split("_")[0].replace("-db", "")


def service_rank(outcome: Outcome, ranking: Ranking) -> int | None:
    """1-based, once repeated services collapse to their first appearance."""
    distinct = list(dict.fromkeys(to_service(service) for service, _ in ranking))
    answer = to_service(outcome.service)
    return distinct.index(answer) + 1 if answer in distinct else None


def indicator_rank(outcome: Outcome, ranking: Ranking) -> int | None:
    """1-based place in the list as given: upstream collapses repeats only for services."""
    answer = (outcome.service, outcome.indicator)
    return ranking.index(answer) + 1 if answer in ranking else None


def accuracy(ranks: list[int | None]) -> dict:
    """AC@k and Avg@5 as in RCAEval/benchmark/evaluation.py. None means the answer was never ranked."""
    n = len(ranks)

    def hits(k):
        return sum(r is not None and r <= k for r in ranks)

    average = [sum(r is not None and r <= k for k in range(1, 6)) / 5 for r in ranks]
    return {
        "ac@1": proportion(hits(1), n),
        "ac@3": proportion(hits(3), n),
        "avg@5": {"value": round(float(np.mean(average)), 4) if n else None, "n": n, "ci95": bootstrap(average)},
    }


def bootstrap(values: list[float]) -> list[float] | None:
    """Percentile interval for a mean that is not a proportion."""
    if not values:
        return None
    draws = np.random.default_rng(0).choice(values, (2000, len(values))).mean(axis=1)
    return [round(float(q), 4) for q in np.percentile(draws, [2.5, 97.5])]


def rca(pairs: list[tuple[Outcome, Ranking]]) -> dict:
    return {
        "service": accuracy([service_rank(o, r) for o, r in pairs]),
        "indicator": accuracy([indicator_rank(o, r) for o, r in pairs if o.indicator]),
    }


def end_to_end(outcomes: list[Outcome], choose) -> dict:
    """An undetected case, or a detection without the chosen analysis, is wrong."""
    chosen = [(o, choose(o.detection) if o.detection else None) for o in outcomes]
    found = [(o, a) for o, a in chosen if a]
    correct = defaultdict(list)
    for outcome, analysis in found:
        correct[analysis.label].append(service_rank(outcome, analysis.ranking) == 1)
    ages = [a.at_s - o.detection.detected_s for o, a in found]
    return {
        **rca([(o, a.ranking if a else []) for o, a in chosen]),
        "analysed": len(found),
        "median_age_s": median(ages),
        "confidence_labels": {label: proportion(sum(hits), len(hits)) for label, hits in sorted(correct.items())},
    }


def first_analysis_delay(outcomes: list[Outcome]) -> dict:
    detected = [o.detection for o in outcomes if o.detection]
    delays = [i.analyses[0].at_s - i.detected_s for i in detected if i.analyses]
    return {
        "limit_s": FIRST_WITHIN_S,
        "detected": len(detected),
        "never_analysed": len(detected) - len(delays),
        "too_late": sum(d > FIRST_WITHIN_S for d in delays),
        "median_s": median(delays),
        "p90_s": p90(delays),
        "max_s": round(max(delays), 1) if delays else None,
    }


def given_fault_time(outcomes: list[Outcome]) -> dict:
    """Failed, empty and missing answers are wrong. Without a symptom there was no question to answer."""
    asked = [o for o in outcomes if o.given_status != "no_symptom"]
    return {
        **rca([(o, o.given) for o in asked]),
        "answers": dict(sorted(Counter(o.given_status for o in outcomes).items())),
        # there the symptom handed over is already the answer
        "symptom_not_true_service": rca([(o, o.given) for o in asked if not o.symptom_is_true_service])["service"],
    }


def median(values: list[float]) -> float | None:
    return round(float(np.median(values)), 1) if values else None


def p90(values: list[float]) -> float | None:
    return round(float(np.percentile(values, 90)), 1) if values else None


def chance(outcomes: list[Outcome]) -> dict:
    """How often a healthy stretch as long as the post-fault one has a detection by the same rule."""
    hits, lengths, found = [], [], []
    for o in outcomes:
        length = min(o.duration_s - o.inject_s, o.inject_s - WARMUP_S)
        if length <= 0:
            continue
        found.append(opened_in(o.incidents, o.inject_s, o.inject_s + length) is not None)
        for i in range(int((o.inject_s - WARMUP_S) // length)):
            end = o.inject_s - i * length
            # an incident opened at the very moment of injection belongs to the fault side
            healthy = [x for x in o.incidents if x.detected_s < o.inject_s]
            hits.append(opened_in(healthy, end - length, end) is not None)
            lengths.append(length)
    return {
        **proportion(sum(hits), len(hits)),
        # the detection rate to compare with it: only as long after the fault as the case's healthy window
        "detection_within_window": proportion(sum(found), len(found)),
        "window_s": {"min": min(lengths), "median": median(lengths), "max": max(lengths)} if lengths else None,
        "post_fault_window_s_median": median([o.duration_s - o.inject_s for o in outcomes]),
    }


def headline(outcomes: list[Outcome]) -> dict:
    return {
        "detection": proportion(sum(o.detection is not None for o in outcomes), len(outcomes)),
        "first_analysis_delay": first_analysis_delay(outcomes),
        "rca_end_to_end": {name: end_to_end(outcomes, choose) for name, choose in ANALYSES.items()},
        "rca_given_fault_time": given_fault_time(outcomes),
    }


def summarize(outcomes: list[Outcome]) -> dict:
    valid = [o for o in outcomes if not o.reasons]
    delays = [o.detection.detected_s - o.inject_s for o in valid if o.detection]
    alarms = sum(len(o.false_alarms) for o in valid)
    hours = sum(max(0.0, o.inject_s - WARMUP_S) for o in valid) / 3600
    as_wrong = [
        replace(o, incidents=[], given=[], given_status=o.given_status if o.given_status == "no_symptom" else "invalid")
        if o.reasons
        else o
        for o in outcomes
    ]
    return {
        "cases": len(outcomes),
        "invalid": len(outcomes) - len(valid),
        "valid_only": {
            **headline(valid),
            "chance_detection": chance(valid),
            # an incident already open can absorb the fault's symptoms, so count the misses that had one
            "missed_after_false_alarm": sum(o.detection is None and bool(o.false_alarms) for o in valid),
            "false_alarms": {
                "count": alarms,
                "eligible_healthy_hours": round(hours, 4),
                "per_hour": round(alarms / hours, 4) if hours else None,
            },
            "time_to_detect_s": {
                "n": len(delays),
                "median": median(delays),
                "p90": p90(delays),
            },
        },
        "invalid_as_wrong": headline(as_wrong),
    }


def by_dataset(outcomes: list[Outcome], summary) -> dict:
    """Overall and per dataset. Refuses to mix the two sides of the split."""
    sides = {split.side_of(o.case_id) for o in outcomes}
    if len(sides) != 1:
        raise ValueError(f"cannot aggregate over {sorted(sides) or 'nothing'}")
    groups = defaultdict(list)
    for outcome in outcomes:
        groups[outcome.case_id.split("/")[0]].append(outcome)
    return {
        "overall": summary(outcomes),
        "datasets": {name: summary(members) for name, members in sorted(groups.items())},
    }


def completeness(split_name: str, case_ids: list[str]) -> dict:
    expected = set(split.load()[split_name])
    if not set(case_ids) <= expected:
        raise ValueError(f"cases outside the {split_name} split")
    missing = len(expected) - len(set(case_ids))
    return {"split": split_name, "partial": missing > 0, "missing_cases": missing}


def truth(case: dataset.Case, metrics: dataset.Metrics) -> Outcome:
    start = int(metrics.times[0])
    return Outcome(case.id, case.service, case.indicator, case.inject_time - start, int(metrics.times[-1]) - start)


def entries(ranking: list[list]) -> Ranking:
    """Metric names back to benchmark indicators; anything else stays without one."""
    return [(service, INDICATORS.get(metric)) for service, metric in ranking]


def outcome_of(item: dict) -> Outcome:
    case = dataset.load(item["case_id"])
    outcome = truth(case, case.metrics())
    outcome.reasons = item["reasons"]
    outcome.incidents = [
        Incident(
            i["onset_s"],
            i["detected_s"],
            [Analysis(a["at_s"], entries(a["ranking"]), a["label"]) for a in i["analyses"]],
        )
        for i in item["incidents"]
    ]
    if item["given"]:
        outcome.given, outcome.given_status = entries(item["given"]["ranking"]), item["given"]["status"]
    return outcome


def merge(shards: list[dict]) -> dict:
    """Collected runs as one. They must have been made the same way and share no case."""
    if len(shards) == 1:
        return shards[0]

    def setup(run):
        kept = ("split", "commit", "dataset_version", "batch_s", "workers")
        return {name: run[name] for name in kept} | {"speed": run["clock"]["speed"]}

    common, cases = setup(shards[0]["run"]), [case for shard in shards for case in shard["cases"]]
    for shard in shards:
        differing = [name for name, value in setup(shard["run"]).items() if value != common[name]]
        if differing:
            raise ValueError(f"shards differ in {', '.join(differing)}")
    if len(engine_versions(cases)) > 1:
        raise ValueError(f"shards differ in engine versions: {engine_versions(cases)}")
    twice = [case_id for case_id, n in Counter(c["case_id"] for c in cases).items() if n > 1]
    if twice:
        raise ValueError(f"collected twice: {twice}")
    return {
        "run": common | {"shards": [shard["run"] for shard in shards]},
        "pipeline": [shard["pipeline"] for shard in shards],
        "cases": cases,
    }


def read_collected(paths: list[str]) -> dict:
    shards = []
    for path in paths:
        with open(path) as f:
            shards.append(json.load(f))
    return merge(shards)


def engine_versions(cases: list[dict]) -> list[str]:
    return sorted({a["engine_version"] for c in cases for i in c["incidents"] for a in i["analyses"]})


def results(collected: dict, scoring_commit: str) -> dict:
    cases, run = collected["cases"], collected["run"]
    dropped = Counter()
    for case in cases:
        dropped.update(case["dropped_rows"])
    return {
        "run": run,
        "scoring_commit": scoring_commit,
        "engine_versions": engine_versions(cases),
        **completeness(run["split"], [c["case_id"] for c in cases]),
        "invalid_cases": {c["case_id"]: c["reasons"] for c in cases if c["reasons"]},
        "dropped_rows": {
            "total": dict(dropped),
            "cases": {c["case_id"]: c["dropped_rows"] for c in cases if any(c["dropped_rows"].values())},
        },
        "pipeline": collected["pipeline"],
        **by_dataset([outcome_of(c) for c in cases], summarize),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("collected", nargs="+", help="files written by collect.py, one per shard")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    replayed = read_collected(args.collected)
    dataset.download([c["case_id"] for c in replayed["cases"]], dataset.SCORING_FILES)
    scored = results(replayed, commit())
    with open(args.out, "w") as f:
        json.dump(scored, f, indent=1)
    print(json.dumps({k: scored[k] for k in ("split", "partial", "missing_cases", "invalid_cases", "overall")}, indent=1))
