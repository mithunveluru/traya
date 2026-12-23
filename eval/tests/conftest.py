import sys
import zipfile
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).parents[1]))

import dataset  # noqa: E402

START = 1_700_000_000
TRACE_HEADER = "time,traceID,spanID,serviceName,methodName,operationName,startTimeMillis,startTime,duration,statusCode,parentSpanID"


@pytest.fixture
def make_case(tmp_path):
    def make(case_id, files):
        path = tmp_path / f"{case_id.replace('/', '-')}.zip"
        with zipfile.ZipFile(path, "w") as archive:
            for name, text in files.items():
                archive.writestr(f"{case_id}/{name}", text)
        return dataset.Case(case_id, zipfile.ZipFile(path))

    return make


@pytest.fixture
def tiny_case(make_case):
    """Two services over four seconds, with a repeated time column, a blank time and blank cells."""
    trace, us = "ab" * 16, START * 1_000_000
    files = {
        "inject_time.txt": str(START + 2),
        "data.csv": "time,front-end_cpu,front-end_latency-90,time,carts-db_mem\n"
        f"{START},1.5,,{START},100\n"
        f"{START + 1},2.5,0.25,{START + 1},\n"
        ",9,9,,9\n"
        f"{START + 3},3.5,0.5,{START + 3},300\n",
        "logs.csv": "time,timestamp,container_name,message,level,req_path,error\n"
        f'00:00,{START}250000001,front-end,"hello, world",info,/cart,\n'
        "00:00,,front-end,no time,info,,\n",
        "traces.csv": f"{TRACE_HEADER}\n"
        f"x,{trace},{'01' * 8},front-end,,GET /,{us // 1000},{us},2500000,,\n"
        f"x,{trace},{'02' * 8},frontendservice,Get,pkg.Svc/Get,{us // 1000},{us + 10},400,13.0,{'01' * 8}\n"
        f"x,{trace},{'03' * 8},front-end,,GET /,,,1,,\n",
    }
    return make_case("RE9-SS/carts_delay/1", files)


@pytest.fixture
def cached_case():
    """Loads a real case, or skips when its archive has not been downloaded."""

    def load(case_id):
        if not (dataset.cache_dir() / f"{case_id.split('/')[0]}.zip").exists():
            pytest.skip("archive not in EVAL_DATA")
        return dataset.load(case_id)

    return load
