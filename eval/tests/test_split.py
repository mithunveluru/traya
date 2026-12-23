from collections import Counter

import pytest

import dataset
import split

SPLITS = split.load()
ALL = SPLITS["development"] + SPLITS["heldout"]


def test_every_case_is_on_one_side():
    assert len(ALL) == len(set(ALL)) == 735


def test_no_group_is_on_both_sides():
    development = {split.group_of(c) for c in SPLITS["development"]}
    heldout = {split.group_of(c) for c in SPLITS["heldout"]}
    assert not development & heldout


def test_suites_of_one_system_and_rerun_batches_share_a_group():
    assert split.group_of("RE1-OB/cartservice_cpu/1") == split.group_of("RE2-OB/cartservice_cpu/3")
    assert split.group_of("RE3-TT/ts-route-service_f3/1") == split.group_of("RE3-TT/ts-route-service_f3_1/1")


def test_committed_split_is_what_the_salted_hash_gives():
    assert split.assign(sorted(ALL)) == {side: SPLITS[side] for side in ("development", "heldout")}
    assert split.ci_subset(SPLITS["development"]) == SPLITS["ci"]


def test_ci_cases_are_development_cases():
    assert len(SPLITS["ci"]) == 6
    assert set(SPLITS["ci"]) <= set(SPLITS["development"])


def test_datasets_are_balanced():
    counts = {side: Counter(c.split("/")[0] for c in SPLITS[side]) for side in ("development", "heldout")}
    assert all(abs(counts["development"][d] - counts["heldout"][d]) <= 5 for d in dataset.MANIFEST)


@pytest.mark.parametrize("name", dataset.MANIFEST)
def test_split_matches_the_archive(name):
    if not (dataset.cache_dir() / f"{name}.zip").exists():
        pytest.skip("archive not in EVAL_DATA")
    assert dataset.case_ids(dataset.open_archive(name)) == sorted(c for c in ALL if c.startswith(name))
