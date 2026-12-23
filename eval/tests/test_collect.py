import json
import os
import shutil
import subprocess
import time
from pathlib import Path

import pytest

import collect

START_MS = 1_800_000_000_000
REAL_MS = START_MS + 10 * 24 * 3600 * 1000


def analysis(second, label, candidates=()):
    result = {"engineVersion": "v1", "confidenceLabel": label, "candidates": list(candidates)}
    return {"ms": START_MS + second * 1000, "result": result}


def incident(**changes):
    metric = {"type": "METRIC", "service": "carts", "ref": "carts:container.cpu.usage"}
    change = {"type": "CHANGE", "service": "orders", "ref": "evt_1"}
    ranked = [
        {"scored": {"candidate": metric, "score": 2}, "normalizedScore": 1},
        {"scored": {"candidate": change, "score": 1}, "normalizedScore": 0.5},
    ]
    row = {
        "id": "inc_1",
        "severity": "high",
        "onset_ms": START_MS + 30_500,
        "detected_ms": START_MS + 95_000,
        "services": [{"service": "carts", "role": "victim"}],
        "events": [{"type": "detect", "service": "carts", "ms": START_MS + 95_000}],
        "analyses": [analysis(300, "Low"), analysis(96, "High", ranked)],
    }
    return row | changes


def test_times_become_case_offsets_and_analyses_are_oldest_first():
    result = collect.on_case_time(incident(), START_MS, REAL_MS)
    assert (result["onset_s"], result["detected_s"]) == (30.5, 95)
    assert result["events"] == [{"type": "detect", "service": "carts", "s": 95}]
    assert [(a["at_s"], a["label"]) for a in result["analyses"]] == [(96, "High"), (300, "Low")]
    assert result["analyses"][0]["ranking"] == [["carts", "container.cpu.usage"], ["orders", None]]


def test_incident_without_analysis_or_children():
    result = collect.on_case_time(incident(analyses=None, services=None, events=None), START_MS, REAL_MS)
    assert (result["analyses"], result["services"], result["events"]) == ([], [], [])


def test_correlation_candidates_have_no_wrapper():
    candidate = {"candidate": {"type": "METRIC", "service": "a", "ref": "a:m"}, "score": 1}
    assert collect.ranking([candidate]) == [["a", "m"]]


@pytest.mark.parametrize("detected_ms", [REAL_MS + 5000, START_MS - 1])
def test_times_off_the_shared_clock_are_refused(detected_ms):
    with pytest.raises(ValueError, match="shared clock"):
        collect.on_case_time(incident(detected_ms=detected_ms), START_MS, REAL_MS)


def test_a_run_cut_short_has_no_valid_case(tmp_path):
    path = tmp_path / "run.jsonl"
    case = {"case_id": "c", "tenant": "t", "sim_start_ms": 0, "reasons": []}
    path.write_text("\n".join(json.dumps(x) for x in ({"run": {"clock": {"real_start_ms": 1}}}, {"case": case})))
    [collected] = collect.collect(str(path), lambda _: [])["cases"]
    assert collected["reasons"] == ["run ended before the pipeline was checked"]


def _have_image() -> bool:
    if not shutil.which("docker"):
        return False
    return subprocess.run(["docker", "image", "inspect", "postgres:16"], capture_output=True).returncode == 0


@pytest.fixture
def postgres():
    if not _have_image():
        pytest.skip("needs docker and the postgres:16 image")
    name = f"traya-eval-test-{os.getpid()}"
    environment = [x for v in ("USER", "PASSWORD", "DB") for x in ("-e", f"POSTGRES_{v}=traya")]
    subprocess.run(["docker", "run", "-d", "--rm", "--name", name, *environment, "postgres:16"], check=True, capture_output=True)

    def psql(sql):
        command = ["docker", "exec", "-i", name, "psql", "-h", "127.0.0.1", "-U", "traya", "-v", "ON_ERROR_STOP=1"]
        return subprocess.run(command, input=sql, text=True, capture_output=True)

    try:
        # over TCP, because the image's own setup server listens only on the socket
        while psql("SELECT 1").returncode:
            time.sleep(0.5)
        migrations = Path(__file__).parents[2] / "infrastructure/migrations/postgres"
        for file in sorted(migrations.glob("V*.sql"), key=lambda p: int(p.name[1:].split("__")[0])):
            psql(file.read_text()).check_returncode()
        psql.container = name
        yield psql
    finally:
        subprocess.run(["docker", "rm", "-fv", name], capture_output=True)


def test_query_against_the_real_schema(postgres):
    early, late = (json.dumps(analysis(0, label)["result"]) for label in ("High", "Low"))
    postgres(f"""
        INSERT INTO tenants VALUES ('eval_a', 'a'), ('eval_b', 'b');
        INSERT INTO services (id, tenant_id, name) VALUES ('s1', 'eval_a', 'carts'), ('s2', 'eval_b', 'orders');
        INSERT INTO incidents (id, tenant_id, title, status, severity, onset_at, detected_at) VALUES
          ('inc_2', 'eval_a', 't', 'open', 'low', to_timestamp(1800000150), to_timestamp(1800000200)),
          ('inc_1', 'eval_a', 't', 'analyzed', 'high', to_timestamp(1800000030.5), to_timestamp(1800000095)),
          ('inc_b', 'eval_b', 't', 'open', 'low', to_timestamp(1800000150), to_timestamp(1800000200));
        INSERT INTO incident_services VALUES ('inc_1', 's1', 'victim');
        INSERT INTO incident_events (incident_id, seq, ts, event_type, service_name, detail)
          VALUES ('inc_1', 1, to_timestamp(1800000095), 'detect', 'carts', 'd');
        INSERT INTO analysis_results (id, incident_id, engine_version, candidates, confidence, created_at) VALUES
          ('a2', 'inc_1', 'v1', '{late}', 0.1, to_timestamp(1800000300)),
          ('a1', 'inc_1', 'v1', '{early}', 0.9, to_timestamp(1800000096.25));
    """).check_returncode()
    first, second = [collect.on_case_time(r, START_MS, REAL_MS) for r in collect.fetch("eval_a", postgres.container)]
    assert (first["id"], first["onset_s"], first["detected_s"]) == ("inc_1", 30.5, 95)
    assert first["services"] == [{"service": "carts", "role": "victim"}]
    assert first["events"] == [{"type": "detect", "service": "carts", "s": 95}]
    assert [(a["at_s"], a["label"]) for a in first["analyses"]] == [(96.25, "High"), (300, "Low")]
    assert (second["id"], second["analyses"]) == ("inc_2", [])
    assert collect.fetch("nobody", postgres.container) == []
