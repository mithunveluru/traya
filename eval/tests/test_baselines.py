import json
from pathlib import Path

import numpy as np
import pytest

import baselines
from conftest import START
from dataset import Metrics

UPSTREAM = json.loads(Path(__file__).with_name("upstream_ranks.json").read_text())


def metrics(**columns):
    names = [c.replace("__", "-") for c in columns]
    return Metrics(names, np.arange(6), np.array(list(columns.values()), dtype=float).T)


def test_highest_z_takes_falls_as_well_as_rises_and_ignores_blanks():
    found = baselines.highest_z(
        metrics(a_cpu=[10, 12, 10, 12, np.nan, 1], b_mem=[1, 2, 1, 2, 3, 3], c_error=[0, 0, 0, 0, 9, 9]), 4
    )
    assert found == [("a", "cpu"), ("b", "mem")]


def test_a_constant_that_does_not_sum_exactly_is_still_constant():
    flat = np.full(100, 0.1)
    assert flat.std() > 0
    data = Metrics(["a_error", "b_cpu"], np.arange(102), np.array([[*flat, 5, 6], [1, 2] * 50 + [30, 31]]).T)
    for ranker in baselines.BASELINES.values():
        assert ranker(data, 100) == [("b", "cpu")]


def test_the_sample_at_the_fault_time_is_after_it():
    spike = metrics(a_cpu=[1, 2, 1, 2, 50, 2], b_cpu=[1, 2, 1, 2, 3, 4])
    for ranker in baselines.BASELINES.values():
        assert ranker(spike, 4)[0] == ("a", "cpu")


def test_rankers_are_told_the_exact_fault_time(tiny_case, monkeypatch):
    case_id = "RE1-SS/carts_cpu/3"
    monkeypatch.setattr(baselines.dataset, "load", lambda _: baselines.dataset.Case(tiny_case.id, tiny_case.archive))
    monkeypatch.setattr(baselines.score, "truth", lambda *_: baselines.score.Outcome(case_id, "carts", None, 2, 3))
    asked = []
    monkeypatch.setattr(baselines, "BASELINES", {"spy": lambda _, at: asked.append(at) or []})
    baselines.rank([case_id])
    baselines.rank([case_id], {case_id: 3})
    assert asked == [START + 2, START + 3]


def test_upstream_scores_only_rises():
    data = metrics(a_cpu=[10, 12, 10, 12, 2, 1], b_mem=[1, 2, 1, 2, 3, 4])
    assert baselines.baro(data, 4) == baselines.n_sigma(data, 4) == [("b", "mem"), ("a", "cpu")]


@pytest.mark.parametrize("case_id", UPSTREAM)
@pytest.mark.parametrize("name", ["baro", "n_sigma"])
def test_same_ranking_as_rcaeval(cached_case, case_id, name):
    case = cached_case(case_id)
    ranked = baselines.BASELINES[name](case.metrics(), case.inject_time)
    assert ["_".join(entry) for entry in ranked] == UPSTREAM[case_id][name]


def test_a_missed_case_counts_as_wrong(cached_case):
    case = cached_case("RE1-OB/cartservice_disk/1")
    result = baselines.scores(*baselines.rank([case.id], detected={case.id: None}))
    assert result["baro"]["overall"]["service"]["ac@1"]["hits"] == 0


def test_a_second_block_leaves_out_cases_that_were_never_asked(monkeypatch):
    ids = [c for c in baselines.score.split.load()["development"] if c.startswith("RE1-SS/carts_cpu")][:2]
    right = {c: [("carts", "cpu")] if c == ids[0] else [] for c in ids}
    monkeypatch.setattr(baselines, "BASELINES", {"one": None})
    outcomes = [baselines.score.Outcome(c, "carts", "cpu", 1, 2) for c in ids]
    monkeypatch.setattr(baselines, "rank", lambda *_: (outcomes, {"one": right}))
    traya = {c: baselines.score.Outcome(c, "carts", "cpu", 1, 2, given_status=s) for c, s in zip(ids, ("empty", "no_symptom"))}
    blocks = baselines.blocks(ids, traya, detected=False)
    hits = {name: b["one"]["overall"]["service"]["ac@1"] for name, b in blocks.items()}
    assert (hits["baselines"]["hits"], hits["baselines"]["n"]) == (1, 2)
    asked = hits["baselines_where_traya_was_asked"]
    assert (asked["hits"], asked["n"]) == (1, 1)
    # Traya was asked with the true fault time, so detected times are no comparison
    assert list(baselines.blocks(ids, traya, detected=True)) == ["baselines"]
    nobody = {c: baselines.score.Outcome(c, "carts", "cpu", 1, 2, given_status="no_symptom") for c in ids}
    assert baselines.blocks(ids, nobody, detected=False)["baselines_where_traya_was_asked"] is None
