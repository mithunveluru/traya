import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest
import requests
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import (
    ExportMetricsPartialSuccess,
    ExportMetricsServiceRequest,
    ExportMetricsServiceResponse,
)

import dataset
import given
import pipeline
import replay
import score
from convert import Export

SPEED = 60


@pytest.fixture
def server(monkeypatch):
    """Gateway and intelligence in one. `answers` holds statuses to give the gateway's callers before 200."""

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            time.sleep(server.delay_s)
            server.seen.append((time.time_ns(), self.path, dict(self.headers), body))
            asked = self.path == "/api/v1/correlate"
            status = 200 if asked or not server.answers else server.answers.pop(0)
            answer = b""
            if asked:
                answer = json.dumps(server.causes).encode()
            elif status == 200 and self.path == "/v1/metrics" and server.reject:
                partial = ExportMetricsPartialSuccess(rejected_data_points=server.reject)
                answer = ExportMetricsServiceResponse(partial_success=partial).SerializeToString()
            self.send_response(status)
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)

        def log_message(self, *_):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.seen, server.answers, server.reject, server.delay_s = [], [], 0, 0
    server.causes = {"candidates": [{"candidate": {"type": "METRIC", "service": "carts", "ref": "carts:m"}}]}
    server.url = f"http://127.0.0.1:{server.server_port}"
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setattr(given, "ASK_AFTER_S", 30)
    yield server
    server.shutdown()


@pytest.fixture
def clock():
    now = time.time_ns() // 1_000_000
    return replay.Clock(now, now - replay.EARLIEST_MS, SPEED)


@pytest.fixture
def run_case(server, clock, tiny_case, monkeypatch):
    monkeypatch.setattr(dataset, "load", lambda _: tiny_case)
    return lambda url=server.url: replay.replay(tiny_case.id, "r1", clock, (url, server.url), 1, "jwt")


def test_clock_reads_the_shared_variables(monkeypatch):
    for name, value in (("REAL_START_MS", "1000"), ("SIM_START_MS", "500"), ("SPEED", "2.5")):
        monkeypatch.setenv(f"TRAYA_CLOCK_{name}", value)
    monkeypatch.setattr(replay.time, "time_ns", lambda: 3000 * 1_000_000)
    assert replay.Clock.from_env().now_ns() == (500 + 2000 * 2.5) * 1_000_000


def test_case_is_paced_on_the_scaled_clock(server, clock, run_case):
    result = run_case()

    assert result.reasons == []
    assert (result.sent, result.accepted, result.rejected, result.retried) == (11, 11, 0, 0)
    assert result.dropped_rows == {"metrics": 1, "logs": 1, "traces": 1}
    assert clock.real_start_ms <= result.started_ms < result.finished_ms
    metrics = [(at, ExportMetricsServiceRequest.FromString(b)) for at, path, _, b in server.seen if path == "/v1/metrics"]
    sampled = []
    for arrived, request in metrics:
        sampled.append(request.resource_metrics[0].scope_metrics[0].metrics[0].gauge.data_points[0].time_unix_nano)
        sim_arrival = clock.sim_start_ms * 1_000_000 + (arrived - clock.real_start_ms * 1_000_000) * SPEED
        assert 1 <= (sim_arrival - sampled[-1]) / 1e9 < 1 + replay.MAX_LAG_S
    assert min(sampled) == result.sim_start_ms * 1_000_000
    headers = server.seen[0][2]
    assert headers["Content-Type"] == "application/x-protobuf"
    assert headers["Authorization"] == f"Bearer {replay.token_of(result.tenant)}"


def test_causes_are_asked_for_during_the_replay_at_the_shifted_fault_time(server, clock, run_case):
    result = run_case()
    [(arrived, _, headers, body)] = [s for s in server.seen if s[1] == "/api/v1/correlate"]
    onset_ms = result.sim_start_ms + 2000
    assert json.loads(body) == {
        "service": "front-end",
        "signalName": "http.server.request.duration.p90",
        "onsetMillis": onset_ms,
    }
    assert headers["Authorization"] == "Bearer jwt"
    sim_arrival_ms = clock.sim_start_ms + (arrived / 1e6 - clock.real_start_ms) * SPEED
    assert 30 <= (sim_arrival_ms - onset_ms) / 1000 < 60
    assert (result.given["status"], result.given["ranking"]) == ("ok", [["carts", "m"]])
    assert 30 <= result.given["asked_s"] <= result.given["answered_s"] < 60


def test_a_case_without_entry_latency_is_still_replayed(server, run_case, monkeypatch):
    def none(*_):
        raise given.NoSymptomError("no entry latency")

    monkeypatch.setattr(given, "symptom", none)
    result = run_case()
    assert result.reasons == [] and result.accepted == 11
    assert (result.given["status"], result.given["error"]) == ("no_symptom", "no entry latency")
    assert not [s for s in server.seen if s[1] == "/api/v1/correlate"]


def test_slow_gateway_makes_the_case_late(server, run_case):
    server.delay_s = 0.7
    result = run_case()
    assert result.max_lag_s >= 0.7 * SPEED
    assert "behind" in result.reasons[0]


def test_lost_connection_fails_the_case_without_raising(run_case):
    result = run_case("http://127.0.0.1:9")
    assert "ConnectionError" in result.reasons[0]
    assert (result.accepted, result.given) == (0, None)


@pytest.mark.parametrize("status", [500, 503])
def test_a_batch_that_may_be_half_stored_is_not_resent(server, run_case, status):
    server.answers = [status]
    result = run_case()
    assert str(status) in result.reasons[0]
    assert len([s for s in server.seen if s[1].startswith("/v1/")]) == 1


def test_a_broken_case_does_not_end_the_run(monkeypatch, clock):
    class Pool:
        def __init__(self, *_, **__):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *_):
            pass

        def submit(self, _, case_id, *__):
            future = replay_future()
            if case_id == "bad":
                future.set_exception(OSError("disk"))
            else:
                future.set_result(replay.Replay(case_id, "t"))
            return future

    from concurrent.futures import Future as replay_future

    monkeypatch.setattr(replay, "ProcessPoolExecutor", Pool)
    done = {r.case_id: r for r in replay.replay_all(["bad", "good"], "r", clock, (), 1, 1, {"bad": "", "good": ""})}
    assert "OSError" in done["bad"].reasons[0] and done["good"].reasons == []


def test_results_are_on_disk_as_each_case_ends(tmp_path):
    path = tmp_path / "run.jsonl"

    def cases():
        yield replay.Replay("one", "t")
        assert [list(json.loads(line)) for line in path.read_text().splitlines()] == [["run"], ["case"]]
        raise KeyboardInterrupt

    with pytest.raises(KeyboardInterrupt):
        replay.write_run(str(path), {"name": "r"}, cases(), dict)
    assert len(path.read_text().splitlines()) == 2


def send(server):
    result = replay.Replay("c", "t")
    replay.send(requests.Session(), server.url, Export(0, "/v1/metrics", 7, b""), result)
    return result


def test_shed_requests_are_retried(server):
    server.answers = [429, 429]
    result = send(server)
    assert (result.sent, result.accepted, result.retried) == (7, 7, 14)


def test_endless_shedding_is_an_error(server, monkeypatch):
    monkeypatch.setattr(replay.time, "sleep", lambda _: None)
    server.answers = [429] * replay.ATTEMPTS
    with pytest.raises(replay.SendError):
        send(server)


def test_partial_rejection_invalidates_the_case(server, run_case):
    server.reject = 2
    result = run_case()
    batches = [s for s in server.seen if s[1] == "/v1/metrics"]
    assert result.rejected == 2 * len(batches) > 0
    assert result.accepted == result.sent - result.rejected
    assert "rejected" in result.reasons[0]


def test_tenant_hides_the_case_and_changes_per_run():
    tenant = replay.tenant_of("r1", "RE1-OB/cartservice_cpu/1")
    assert "cart" not in tenant and "RE1" not in tenant
    # it ends up in the name of an environment variable
    assert f"EVAL_JWT_{tenant}".isidentifier()
    assert tenant != replay.tenant_of("r2", "RE1-OB/cartservice_cpu/1")


def test_the_ledger_only_moves_forward(tmp_path, monkeypatch):
    monkeypatch.setenv("EVAL_DATA", str(tmp_path))
    for sim_ms in (5000, 9000, 7000):
        replay.record_time(sim_ms)
    assert replay.ledger().read_text() == "9000"


def test_watching_a_run_records_its_simulated_time(tmp_path, monkeypatch, clock):
    monkeypatch.setenv("EVAL_DATA", str(tmp_path))
    monkeypatch.setattr(pipeline, "observe_kafka", lambda _: pipeline.Sample(0, 0))
    monkeypatch.setattr(pipeline, "observe_services", lambda _: pipeline.Sample(0, 0))
    monitor = replay.watch(clock, "kafka", "host")
    monitor.services.step()
    assert clock.sim_start_ms < int(replay.ledger().read_text()) <= clock.now_ns() / 1e6


def test_simulated_time_never_overlaps_an_earlier_run(tmp_path, monkeypatch):
    monkeypatch.setenv("EVAL_DATA", str(tmp_path))
    now = 1_800_000_000_000
    first = replay.sim_start_ms(now)
    assert first == now - replay.EARLIEST_MS
    replay.record_time(first + 30 * replay.HOUR_MS)
    assert replay.sim_start_ms(now + replay.HOUR_MS) == first + 31 * replay.HOUR_MS
    replay.record_time(now - replay.HOUR_MS)
    with pytest.raises(SystemExit):
        replay.sim_start_ms(now)


def selected(split_name, shard=None, datasets=None):
    parser = argparse.ArgumentParser()
    replay.add_selection(parser)
    words = ["--split", split_name] + (["--shard", shard] if shard else [])
    return replay.select(parser.parse_args(words + (["--datasets", *datasets] if datasets else [])))


@pytest.mark.parametrize("n", [1, 7, 16])
def test_shards_cover_every_case_once_and_share_out_each_dataset(n):
    everything = replay.split.load()["development"]
    shards = [selected("development", f"{i}/{n}") for i in range(1, n + 1)]
    assert sorted(c for shard in shards for c in shard) == sorted(everything)
    for name in dataset.DATASETS:
        counts = [sum(c.startswith(name) for c in shard) for shard in shards]
        assert max(counts) - min(counts) <= 1
    assert max(map(len, shards)) - min(map(len, shards)) <= 1


def test_choosing_datasets_does_not_move_cases_between_shards():
    whole = selected("development", "2/5")
    assert selected("development", "2/5", ["RE1-SS"]) == [c for c in whole if c.startswith("RE1-SS")]


def test_unavailable_cases_are_left_out_and_counted_as_missing(capsys):
    heldout = selected("heldout")
    assert set(replay.split.load()["heldout"]) - set(heldout) == set(dataset.UNAVAILABLE)
    # standard output of `env` is read by a shell
    out, err = capsys.readouterr()
    assert out == "" and "3 cases" in err
    assert score.completeness("heldout", heldout) == {"split": "heldout", "partial": True, "missing_cases": 3}


@pytest.mark.parametrize("shard", ["0/3", "4/3", "1", "a/b", "1/0", "-1/3"])
def test_an_impossible_shard_is_refused(shard):
    with pytest.raises(SystemExit):
        selected("ci", shard)
