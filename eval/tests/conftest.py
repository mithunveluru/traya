import os
import sys
from pathlib import Path

import pyarrow as pa
import pyarrow.parquet as pq
import pytest
import requests

sys.path.insert(0, str(Path(__file__).parents[1]))

import dataset  # noqa: E402

START = 1_700_000_000
TRACE_TYPES = {"startTimeMillis": pa.int64(), "startTime": pa.int64(), "duration": pa.int64(), "statusCode": pa.int64()}


@pytest.fixture
def make_case(tmp_path):
    """A case from its injection time and the columns of each file, None being a null."""

    def make(case_id, inject_time, **tables):
        folder = tmp_path / case_id.replace("/", "-")
        folder.mkdir()
        (folder / "inject_time.txt").write_text(str(inject_time))
        for name, columns in tables.items():
            pq.write_table(pa.table(columns), folder / f"{name}.parquet")
        return dataset.Case(case_id, {path.name: path for path in folder.iterdir()})

    return make


@pytest.fixture
def tiny_case(make_case):
    """Two services over four seconds, with a blank time, blank cells and a blank message."""
    trace, us = "ab" * 16, START * 1_000_000
    spans = {
        "traceID": [trace] * 3,
        "spanID": ["01" * 8, "02" * 8, "03" * 8],
        "serviceName": ["front-end", "frontendservice", "front-end"],
        "operationName": ["GET /", "pkg.Svc/Get", "GET /"],
        "startTime": [us, us + 10, None],
        "duration": [2500000, 400, 1],
        "statusCode": [None, 13, None],
        "parentSpanID": [None, "01" * 8, None],
    }
    return make_case(
        "RE9-SS/carts_delay/1",
        START + 2,
        metrics={
            "time": [START, START + 1, None, START + 3],
            "front-end_cpu": [1.5, 2.5, 9.0, 3.5],
            "front-end_latency-90": [None, 0.25, 9.0, 0.5],
            "carts-db_mem": [100.0, None, 9.0, 300.0],
        },
        logs={
            "timestamp": [START, None, START + 1],
            "container_name": ["front-end"] * 3,
            "message": ["hello, world", "no time", None],
        },
        traces={k: pa.array(v, TRACE_TYPES.get(k, pa.large_string())) for k, v in spans.items()},
    )


@pytest.fixture
def ci_case():
    """A real case, fetched if need be. Without a network the test is skipped, except in CI."""

    def load(case_id):
        try:
            dataset.download([case_id])
        except requests.ConnectionError:
            if os.environ.get("CI"):
                raise
            pytest.skip("cannot reach the dataset host")
        return dataset.load(case_id)

    return load
