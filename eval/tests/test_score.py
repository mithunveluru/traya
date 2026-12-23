import pytest

import dataset
import score
from score import Analysis, Incident, Outcome

RIGHT, WRONG = [("carts", "cpu")], [("orders", "cpu")]


def outcome(case_id="RE1-SS/carts_cpu/1", incidents=(), **kwargs):
    return Outcome(case_id, "carts", "cpu", 460, 1000, list(incidents), **kwargs)


def incident(onset_s, detected_s, *analyses):
    return Incident(onset_s, detected_s, [Analysis(*a) for a in analyses])


def test_wilson_matches_known_values():
    assert score.wilson(8, 10) == [0.4902, 0.9433]
    assert score.wilson(0, 10) == [0.0, 0.2775]
    assert score.wilson(0, 0) is None


def test_services_collapse_and_indicators_do_not():
    ranking = [("orders", "cpu"), ("orders", "cpu"), ("carts-db", "cpu"), ("carts", "cpu")]
    assert score.service_rank(outcome(), ranking) == 2
    assert score.indicator_rank(outcome(), ranking) == 4
    assert score.service_rank(outcome(), [("orders", None)]) is None


def test_accuracy_uses_the_benchmark_definitions():
    result = score.accuracy([1, 3, 6, None])
    assert (result["ac@1"]["value"], result["ac@3"]["value"]) == (0.25, 0.5)
    # AC@1..5 are 1/4, 1/4, 2/4, 2/4, 2/4
    assert result["avg@5"]["value"] == 0.4


def test_detection_needs_onset_after_injection_and_opening_before_the_end():
    case = outcome(incidents=[incident(459, 520), incident(470, 700), incident(460, 600), incident(900, 1001)])
    assert case.detection.detected_s == 600
    assert [i.detected_s for i in case.false_alarms] == [520]
    assert outcome(incidents=[incident(900, 1001)]).detection is None


def test_warm_up_covers_window_samples_and_sustain():
    assert score.WARMUP_S == 90 + 10 + 60


def test_chance_uses_healthy_windows_and_says_how_long():
    # 300 healthy seconds after the warm-up against 540 after the fault
    alarm, crossing = incident(200, 300), incident(400, 470)
    result = score.chance([outcome(incidents=[alarm]), outcome(incidents=[crossing]), outcome()])
    assert (result["hits"], result["n"]) == (1, 3)
    assert result["window_s"] == {"min": 300, "median": 300, "max": 300}
    assert result["post_fault_window_s_median"] == 540
    # opened at the moment of injection: the fault side's
    assert score.chance([outcome(incidents=[incident(400, 460)])])["hits"] == 0


def test_detection_is_also_reported_within_the_chance_window():
    # 300 s windows: opened 300 s after the fault counts, 301 does not
    cases = [outcome(incidents=[incident(470, d)]) for d in (760, 761)] + [outcome()]
    no_window = Outcome("RE1-SS/carts_cpu/1", "carts", "cpu", 100, 1000, [incident(200, 300)])
    result = score.chance([*cases, no_window])["detection_within_window"]
    assert (result["hits"], result["n"]) == (1, 3)


def test_chance_tiles_a_long_healthy_period():
    # 160 to 1160 holds two 400 s windows, 760 to 1160 and 360 to 760
    case = Outcome("RE1-SS/carts_cpu/1", "carts", "cpu", 1160, 1560, [incident(400, 500), incident(200, 300)])
    result = score.chance([case])
    assert (result["hits"], result["n"]) == (1, 2)


def test_three_analyses_are_scored_under_their_own_names():
    found = incident(470, 500, (510, WRONG, "High"), (620, RIGHT, "Low"), (900, WRONG, "Medium"))
    late = incident(470, 500, (621, RIGHT, "High"))
    result = score.headline([outcome(incidents=[found]), outcome(incidents=[late]), outcome()])["rca_end_to_end"]
    first, settled, last = (result[k] for k in ("first_analysis", "latest_within_120s", "last_overall"))
    assert [r["service"]["ac@1"]["hits"] for r in (first, settled, last)] == [0, 1, 1]
    assert [r["service"]["ac@1"]["n"] for r in (first, settled, last)] == [3, 3, 3]
    assert [r["analysed"] for r in (first, settled, last)] == [1, 1, 2]
    assert first["confidence_labels"]["High"]["value"] == 0
    assert list(settled["confidence_labels"]) == ["Low"]
    assert (first["median_age_s"], last["median_age_s"]) == (10, 260.5)


def test_a_first_analysis_after_a_minute_is_too_late():
    in_time, late = (outcome(incidents=[incident(470, 500, (at, RIGHT, "High"))]) for at in (560, 561))
    unanalysed = outcome(incidents=[incident(470, 500)])
    result = score.headline([in_time, late, unanalysed, outcome()])
    first = result["rca_end_to_end"]["first_analysis"]
    assert (first["service"]["ac@1"]["hits"], first["service"]["ac@1"]["n"], first["analysed"]) == (1, 4, 1)
    assert first["confidence_labels"] == {"High": score.proportion(1, 1)}
    # the other two readings have their own rules
    assert result["rca_end_to_end"]["latest_within_120s"]["service"]["ac@1"]["hits"] == 2
    assert result["first_analysis_delay"] == {
        "limit_s": 60,
        "detected": 3,
        "never_analysed": 1,
        "too_late": 1,
        "median_s": 60.5,
        "p90_s": 60.9,
        "max_s": 61,
    }


def test_a_case_without_a_symptom_is_not_asked_for_causes():
    reason = {"given_status": "no_symptom"}
    cases = [outcome(given=RIGHT, given_status="ok"), outcome(**reason), outcome(**reason, reasons=["lost"])]
    result = score.summarize(cases)
    for part, n in (("valid_only", 1), ("invalid_as_wrong", 1)):
        given_time = result[part]["rca_given_fault_time"]
        assert given_time["service"]["ac@1"]["n"] == n
    assert result["valid_only"]["rca_given_fault_time"]["answers"] == {"no_symptom": 1, "ok": 1}
    assert result["valid_only"]["detection"]["n"] == 2


def test_a_label_is_right_only_when_the_first_service_is():
    second = incident(470, 500, (510, WRONG + RIGHT, "High"))
    result = score.end_to_end([outcome(incidents=[second])], score.ANALYSES["first_analysis"])
    assert result["confidence_labels"]["High"]["hits"] == 0


def test_given_fault_time_counts_failures_as_wrong():
    front = Outcome("RE3-SS/front-end_f1/1", "front-end", None, 460, 1000, given=[("front-end", None)], given_status="ok")
    cases = [outcome(given=RIGHT, given_status="ok"), outcome(given_status="empty"), outcome(), front]
    result = score.given_fault_time(cases)
    assert (result["service"]["ac@1"]["hits"], result["service"]["ac@1"]["n"]) == (2, 4)
    assert result["answers"] == {"empty": 1, "missing": 1, "ok": 2}
    assert (result["symptom_not_true_service"]["ac@1"]["hits"], result["symptom_not_true_service"]["ac@1"]["n"]) == (1, 3)


def test_development_and_heldout_are_never_mixed():
    sides = score.split.load()
    pair = [outcome(sides["development"][0]), outcome(sides["heldout"][0])]
    with pytest.raises(ValueError):
        score.by_dataset(pair, len)
    with pytest.raises(ValueError):
        score.completeness("development", [o.case_id for o in pair])


def test_a_partial_set_says_so():
    ci = score.split.load()["ci"]
    assert score.completeness("ci", ci) == {"split": "ci", "partial": False, "missing_cases": 0}
    assert score.completeness("ci", ci[:2]) == {"split": "ci", "partial": True, "missing_cases": 4}


def test_metric_names_map_back_to_indicators():
    named = [["a", "http.server.request.duration.p50"], ["a", "container.memory.usage"], ["a", "other"], ["a", None]]
    assert score.entries(named) == [("a", "latency"), ("a", "mem"), ("a", None), ("a", None)]


CPU, MEM = "container.cpu.usage", "container.memory.usage"


@pytest.fixture
def collected(make_case, monkeypatch):
    """Four development cases, 1000 s long with the fault at 460 s: hit, wrong cause, miss, invalid."""
    start = 1_700_000_000
    files = {"inject_time.txt": str(start + 460), "data.csv": f"time,carts_cpu\n{start},1\n{start + 1000},2\n"}
    ids = [c for c in score.split.load()["development"] if c.startswith("RE1-SS/carts_cpu")][:3]
    ids.append(next(c for c in score.split.load()["development"] if c.startswith("RE1-SS/payment_disk")))
    cases = {c: make_case(c, files) for c in ids}
    monkeypatch.setattr(dataset, "load", cases.__getitem__)

    def analysis(at_s, label, *ranking):
        return {"at_s": at_s, "engine_version": "v1", "label": label, "ranking": [list(r) for r in ranking]}

    def record(case_id, incidents, ranking, reasons=()):
        return {
            "case_id": case_id,
            "reasons": list(reasons),
            "dropped_rows": {"metrics": 2} if reasons else {},
            "given": {"status": "ok" if ranking else "empty", "ranking": ranking},
            "incidents": [{"onset_s": o, "detected_s": d, "analyses": a} for o, d, a in incidents],
        }

    hit = [(200, 260, [analysis(261, "High", ("carts", CPU))]), (470, 560, [analysis(565, "High", ("carts-db", MEM), ("carts", CPU))])]
    wrong = [(500, 660, [analysis(662, "High", ("orders", CPU), ("orders", MEM), ("carts", CPU)), analysis(700, "Low", ("carts", CPU))])]
    # began 5 s before the fault and was opened after it
    miss = [(455, 520, [analysis(521, "Low", ("carts", CPU))])]
    return {
        "run": {"name": "r1", "split": "development", "speed": 20},
        "pipeline": {"drained": True},
        "cases": [
            record(ids[0], hit, [["carts", CPU]]),
            record(ids[1], wrong, [["orders", CPU], ["carts", CPU]]),
            record(ids[2], miss, []),
            record(ids[3], hit, [["payment", CPU]], ["lost"]),
        ],
    }


def test_from_collected_records_to_results(collected):
    result = score.results(collected, "abc123")
    assert result["scoring_commit"] == "abc123"
    assert (result["split"], result["partial"], result["missing_cases"]) == ("development", True, 371)
    assert result["invalid_cases"] == {collected["cases"][3]["case_id"]: ["lost"]}
    assert result["dropped_rows"]["total"] == {"metrics": 2}
    assert (result["engine_versions"], result["run"]["name"]) == (["v1"], "r1")

    overall = result["overall"]
    assert overall == result["datasets"]["RE1-SS"]
    assert (overall["cases"], overall["invalid"]) == (4, 1)
    valid, bound = overall["valid_only"], overall["invalid_as_wrong"]

    assert (valid["detection"]["hits"], valid["detection"]["n"]) == (2, 3)
    assert (bound["detection"]["hits"], bound["detection"]["n"]) == (2, 4)
    assert valid["time_to_detect_s"] == {"n": 2, "median": 150, "p90": 190}
    # 260 in the first case and 520, begun at 455, in the third; three times 460 - 160 healthy seconds
    assert valid["false_alarms"] == {"count": 2, "eligible_healthy_hours": 0.25, "per_hour": 8}
    assert (valid["chance_detection"]["hits"], valid["chance_detection"]["n"]) == (1, 3)
    assert valid["missed_after_false_alarm"] == 1

    first = valid["rca_end_to_end"]["first_analysis"]
    # service ranks 1, 2 and undetected; indicator ranks 2, 3 and undetected
    assert [first["service"][k]["value"] for k in ("ac@1", "ac@3", "avg@5")] == [0.3333, 0.6667, 0.6]
    assert [first["indicator"][k]["value"] for k in ("ac@1", "ac@3", "avg@5")] == [0, 0.6667, 0.4667]
    assert first["confidence_labels"] == {"High": score.proportion(1, 2)}
    assert first["median_age_s"] == 3.5
    last = valid["rca_end_to_end"]["last_overall"]
    assert last["service"]["ac@1"]["hits"] == 2
    assert last["confidence_labels"] == {"High": score.proportion(1, 1), "Low": score.proportion(1, 1)}
    assert bound["rca_end_to_end"]["first_analysis"]["service"]["ac@1"] == score.proportion(1, 4)

    assert valid["rca_given_fault_time"]["service"]["ac@1"] == score.proportion(1, 3)
    assert valid["rca_given_fault_time"]["service"]["ac@3"] == score.proportion(2, 3)
    assert valid["rca_given_fault_time"]["answers"] == {"empty": 1, "ok": 2}
    assert bound["rca_given_fault_time"]["service"]["ac@1"] == score.proportion(1, 4)


def test_baselines_get_the_same_valid_cases_and_the_true_detections(collected):
    import baselines

    ids = [c["case_id"] for c in collected["cases"]]
    outcomes = baselines.valid_outcomes(collected)
    assert list(outcomes) == ids[:3]
    assert baselines.detection_times(outcomes) == {ids[0]: 560, ids[1]: 660, ids[2]: None}


def shard(case_ids, versions=("v1",), **changes):
    clock = {"speed": changes.pop("speed", 10), "real_start_ms": len(case_ids)}
    run = {"name": "r", "split": "ci", "commit": "abc", "dataset_version": "z", "workers": 2, "batch_s": 5, "clock": clock}
    incident = {"analyses": [{"engine_version": v} for v in versions]}
    cases = [{"case_id": c, "incidents": [incident]} for c in case_ids]
    return {"run": run | changes, "pipeline": {"drained": True}, "collected_ms": 1, "cases": cases}


def test_shards_are_merged_and_a_missing_one_leaves_the_set_partial():
    merged = score.merge([shard(["a", "b"]), shard(["c"], versions=())])
    assert [c["case_id"] for c in merged["cases"]] == ["a", "b", "c"]
    shared = {"split": "ci", "commit": "abc", "dataset_version": "z", "workers": 2, "batch_s": 5, "speed": 10}
    assert {k: merged["run"][k] for k in shared} == shared
    assert [s["clock"]["real_start_ms"] for s in merged["run"]["shards"]] == [2, 1]
    assert merged["pipeline"] == [{"drained": True}] * 2
    ci = score.split.load()["ci"]
    ids = [c["case_id"] for c in score.merge([shard(ci[:2]), shard(ci[2:4])])["cases"]]
    assert score.completeness("ci", ids)["missing_cases"] == 2


def test_one_file_is_left_as_it_is():
    one = shard(["a"])
    assert score.merge([one]) == one


@pytest.mark.parametrize(
    "changes",
    [
        {"split": "development"},
        {"commit": "def"},
        {"dataset_version": "y"},
        {"speed": 20},
        {"batch_s": 1},
        {"workers": 4},
        {"versions": ("v2",)},
    ],
)
def test_shards_run_differently_are_not_merged(changes):
    with pytest.raises(ValueError, match=next(iter(changes)).removesuffix("s")):
        score.merge([shard(["a"]), shard(["b"], **changes)])


def test_a_case_in_two_files_is_refused():
    with pytest.raises(ValueError, match="twice"):
        score.merge([shard(["a", "b"]), shard(["b"])])
