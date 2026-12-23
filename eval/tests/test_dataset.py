import hashlib
import json

import numpy as np
import pytest

import dataset
import split
from conftest import START

CI = split.load()["ci"]
ALL = split.load()["development"] + split.load()["heldout"]


def test_metrics_drop_blank_times_and_keep_blank_cells_blank(tiny_case):
    metrics = tiny_case.metrics()
    assert metrics.columns == ["front-end_cpu", "front-end_latency-90", "carts-db_mem"]
    assert metrics.times.tolist() == [START, START + 1, START + 3]
    assert metrics.dropped == 1
    assert np.isnan(metrics.values).tolist() == [[False, True, False], [False, False, True], [False] * 3]
    assert metrics.values[2].tolist() == [3.5, 0.5, 300]


def test_rows_are_text_with_blanks_for_nulls(tiny_case):
    assert [r["message"] for r in tiny_case.logs()] == ["hello, world", "no time", ""]
    assert [r["statusCode"] for r in tiny_case.traces()] == ["", "13", ""]


def test_a_signal_the_case_does_not_have_is_empty(make_case):
    case = make_case("RE1-SS/carts_cpu/1", START, metrics={"time": [START], "a_cpu": [1.0]})
    assert list(case.logs()) == list(case.traces()) == []


@pytest.mark.parametrize(
    "case_id, service, fault, indicator",
    [
        ("RE1-OB/cartservice_disk/1", "cartservice", "disk", "latency"),
        ("RE2-SS/front-end_disk/2", "front-end", "disk", "diskio"),
        ("RE2-SS/carts_loss/2", "carts", "loss", "latency"),
        ("RE2-SS/carts_socket/2", "carts", "socket", "socket"),
        ("RE3-TT/ts-route-service_f3_1/3", "ts-route-service", "f3", None),
    ],
)
def test_labels_follow_the_benchmark(case_id, service, fault, indicator):
    case = dataset.Case(case_id, {})
    assert (case.service, case.fault, case.indicator) == (service, fault, indicator)


def test_every_case_is_pinned_or_listed_as_unavailable():
    for case_id in set(ALL) - set(dataset.UNAVAILABLE):
        assert {"inject_time.txt", "metrics.parquet"} <= set(dataset.pinned(case_id))
    assert set(dataset.UNAVAILABLE) <= set(split.load()["heldout"])
    assert len(dataset.UNAVAILABLE) == 3


@pytest.mark.parametrize("ask", [dataset.load, lambda case_id: dataset.download([case_id])])
def test_an_unavailable_case_is_never_guessed(ask, monkeypatch):
    monkeypatch.setattr(dataset.requests, "Session", None)
    for case_id in dataset.UNAVAILABLE:
        with pytest.raises(dataset.UnavailableError, match="rerun"):
            ask(case_id)


class Host:
    """Answers with the given responses in turn, then with the last one for ever."""

    def __init__(self, *responses):
        self.responses, self.asked = list(responses), []

    def __call__(self):
        return self

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def get(self, url, **_):
        self.asked.append(url)
        response = self.responses.pop(0) if len(self.responses) > 1 else self.responses[0]
        if isinstance(response, bytes):
            response = (200, {}, response)
        answer = dataset.requests.Response()
        answer.status_code, body = response[0], response[2]
        answer.headers.update(response[1])
        answer._content = body
        return answer


CASE = "RE9-SS/carts_cpu/1"
SHA256 = hashlib.sha256(b"parquet").hexdigest()
BLOB = hashlib.sha1(b"blob 2\0" + b"17").hexdigest()


@pytest.fixture
def host(tmp_path, monkeypatch):
    monkeypatch.setenv("EVAL_DATA", str(tmp_path))
    pins = {"re9ss_carts_cpu_1": {"metrics.parquet": [7, SHA256]}}
    monkeypatch.setattr(dataset, "checksums", lambda: pins)
    slept = []
    monkeypatch.setattr(dataset.time, "sleep", slept.append)

    def answering(*responses):
        host = Host(*responses)
        host.pins, host.slept = pins["re9ss_carts_cpu_1"], slept
        host.kept = lambda: [p.read_bytes() for p in tmp_path.rglob("*") if p.is_file()]
        monkeypatch.setattr(dataset.requests, "Session", host)
        return host

    return answering


def test_a_file_is_fetched_once_from_the_pinned_revision(host):
    asked = host(b"parquet")
    dataset.download([CASE])
    dataset.download([CASE])
    [url] = asked.asked
    assert url.endswith(f"/resolve/{dataset.REVISION}/re9ss_carts_cpu_1/metrics.parquet")
    assert dataset.load(CASE).files["metrics.parquet"].read_bytes() == b"parquet"


@pytest.mark.parametrize("name, wrong", [("metrics.parquet", b"parquex"), ("metrics.parquet", b"par"), ("inject_time.txt", b"18")])
def test_a_file_that_does_not_match_its_checksum_is_not_kept(host, name, wrong):
    asked = host(wrong)
    asked.pins.clear()
    asked.pins[name] = [2, BLOB] if name == "inject_time.txt" else [7, SHA256]
    with pytest.raises(ValueError, match="checksum"):
        dataset.download([CASE])
    assert asked.kept() == []


def test_small_files_are_checked_by_their_git_blob_hash(host):
    asked = host(b"17")
    asked.pins.clear()
    asked.pins["inject_time.txt"] = [2, BLOB]
    dataset.download([CASE])
    assert dataset.load(CASE).inject_time == 17


@pytest.mark.parametrize(
    "headers, wait",
    [({"Retry-After": "7"}, 7), ({"RateLimit": '"resolvers";r=0;t=41'}, 41), ({}, 30)],
)
@pytest.mark.parametrize("status", [429, 503])
def test_a_busy_host_is_asked_again_after_the_time_it_names(host, status, headers, wait):
    asked = host((status, headers, b""), b"parquet")
    dataset.download([CASE])
    assert len(asked.asked) == 2 and asked.slept == [wait + 1]
    assert asked.kept() == [b"parquet"]


def test_a_busy_host_is_not_asked_for_ever(host):
    asked = host((429, {"Retry-After": "1"}, b""))
    with pytest.raises(dataset.requests.HTTPError):
        dataset.download([CASE])
    assert len(asked.asked) == dataset.ATTEMPTS


@pytest.mark.parametrize("status", [401, 403, 404])
def test_a_refusal_is_not_retried(host, status):
    asked = host((status, {}, b""))
    with pytest.raises(dataset.requests.HTTPError):
        dataset.download([CASE])
    assert len(asked.asked) == 1


def test_only_the_named_files_are_fetched(host):
    asked = host(b"parquet")
    asked.pins["logs.parquet"] = [7, SHA256]
    dataset.download([CASE], ("metrics.parquet",))
    assert [url.split("/")[-1] for url in asked.asked] == ["metrics.parquet"]
    # known to exist, so not having it is an error and not a case without logs
    with pytest.raises(FileNotFoundError):
        list(dataset.load(CASE).logs())


def test_the_checksums_belong_to_the_pinned_revision():
    pins = json.loads(dataset.CHECKSUMS.read_text())
    assert pins["revision"] == dataset.REVISION and dataset.REVISION in dataset.VERSION
    assert len(pins["cases"]) == 735


@pytest.mark.parametrize("case_id", CI)
def test_real_cases_are_complete(ci_case, case_id):
    case = ci_case(case_id)
    metrics = case.metrics()
    assert metrics.times[0] < case.inject_time < metrics.times[-1]
    assert (metrics.values.shape, metrics.dropped) == ((len(metrics.times), len(metrics.columns)), 0)
    assert any(case.logs()) == any(case.traces()) == case_id.startswith("RE3")
