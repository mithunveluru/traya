import hashlib

import numpy as np
import pytest

import dataset
from conftest import START


def test_metrics_drop_blank_times_and_keep_blank_cells_blank(tiny_case):
    metrics = tiny_case.metrics()
    assert metrics.columns == ["front-end_cpu", "front-end_latency-90", "carts-db_mem"]
    assert metrics.times.tolist() == [START, START + 1, START + 3]
    assert metrics.dropped == 1
    assert np.isnan(metrics.values).tolist() == [[False, True, False], [False, False, True], [False] * 3]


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
    case = dataset.Case(case_id, None)
    assert (case.service, case.fault, case.indicator) == (service, fault, indicator)


class FakeDownload:
    def __init__(self, body):
        self.body = body

    def __enter__(self):
        return self

    def __exit__(self, *_):
        pass

    def raise_for_status(self):
        pass

    def iter_content(self, _):
        yield self.body


def test_download_keeps_only_a_file_that_matches_the_manifest(tmp_path, monkeypatch):
    monkeypatch.setenv("EVAL_DATA", str(tmp_path))
    monkeypatch.setattr(dataset.requests, "get", lambda *_, **__: FakeDownload(b"zip bytes"))
    with pytest.raises(ValueError):
        dataset.download("RE1-OB")
    assert list(tmp_path.iterdir()) == []

    monkeypatch.setitem(dataset.MANIFEST, "RE1-OB", (hashlib.md5(b"zip bytes").hexdigest(), 9))
    assert dataset.download("RE1-OB").read_bytes() == b"zip bytes"
