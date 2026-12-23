import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

import pipeline
from pipeline import DEGRADED, LOSSES, REPORTED, Monitor, Sample, Watch

HEADER = "GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID"
KEY = ("stream-processor", "metrics.events")
TOPICS = ("metrics.events", "logs.events", "traces.events")


def sample(at_ms, done=0, arrived=0, key=KEY, **counters):
    return Sample(at_ms, at_ms, {key: arrived}, {key: done}, counters, {"8082": 1})


def watch(*samples, speed=1):
    """A watch that is stepped by hand through `samples`; an exception among them is raised."""
    queue = iter(samples)

    def look():
        item = next(queue)
        if isinstance(item, Exception):
            raise item
        return item

    watched = Watch(look, speed, interval_s=10)
    for _ in samples[1:]:
        watched.step()
    return watched


def reasons(watched):
    return [b["reason"] for b in watched.breaches]


class Traya:
    """The three metrics pages over real HTTP and the Kafka tool as a program on PATH."""

    def __init__(self, tmp_path, monkeypatch):
        self.tmp_path, self.down, self.servers = tmp_path, set(), []
        self.accepted = dict.fromkeys(("metric", "log", "trace"), 0.0)
        self.written = dict.fromkeys(TOPICS, 0.0)
        self.counters = dict.fromkeys(LOSSES + REPORTED, 0.0)
        self.tick_s = None
        self.offsets = {"stream-processor": [[t, 0, 0, 0] for t in TOPICS], "intelligence-rca": [["incidents.events", 0, 0, 0]]}
        for name in ("PROCESSOR", "INTELLIGENCE", "GATEWAY"):
            monkeypatch.setattr(pipeline, name, self.serve(name))
        program = tmp_path / "docker"
        program.write_text(f'#!/bin/sh\nfor group; do :; done\ncat "{tmp_path}/$group.txt"\n')
        program.chmod(0o755)
        monkeypatch.setenv("PATH", f"{tmp_path}:{os.environ['PATH']}")
        self.write_offsets()

    def write_offsets(self):
        for group, rows in self.offsets.items():
            lines = [f"{group} {t} {p} {c} {e} {'-' if c == '-' else e - c} c /1 c" for t, p, c, e in rows]
            (self.tmp_path / f"{group}.txt").write_text("\n".join([HEADER, *lines]))

    def page(self, name):
        of = {
            "PROCESSOR": LOSSES,
            "INTELLIGENCE": [n for n in REPORTED if "gateway" not in n],
            "GATEWAY": [n for n in REPORTED if "gateway" in n],
        }
        lines = ["# TYPE x counter", "process_start_time_seconds 1.7E9"]
        lines += [f'{n}{{application="x"}} {self.counters[n]}' for n in of[name] if n in self.counters]
        if name == "PROCESSOR":
            lines += [f'traya_processor_records_written_total{{topic="{t}"}} {v}' for t, v in self.written.items()]
        if name == "INTELLIGENCE" and self.tick_s is not None:
            labels = 'code_function="{}",code_namespace="com.traya.intelligence.{}",outcome="{}"'
            timed = [("tick", "incident.DetectionLoop", "SUCCESS", self.tick_s), ("tick", "incident.DetectionLoop", "ERROR", 0.1)]
            timed += [("sweep", "incident.IncidentService", "SUCCESS", 99)]
            lines += [f"tasks_scheduled_execution_seconds_max{{{labels.format(*t[:3])}}} {t[3]}" for t in timed]
        if name == "GATEWAY":
            lines += [f'traya_gateway_signals_accepted_total{{application="x",type="{t}"}} {v}' for t, v in self.accepted.items()]
        return "\n".join(lines) + "\n"

    def serve(self, name):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(handler):
                body = self.page(name).encode()
                handler.send_response(500 if name in self.down else 200)
                handler.send_header("Content-Length", str(len(body)))
                handler.end_headers()
                handler.wfile.write(body)

            def log_message(self, *_):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.servers.append(server)
        return server.server_port


@pytest.fixture
def traya(tmp_path, monkeypatch):
    fake = Traya(tmp_path, monkeypatch)
    monkeypatch.setattr(pipeline, "DRAIN_PAUSE_S", 0.01)
    monkeypatch.setattr(pipeline, "START_WITHIN_S", 0)
    yield fake
    for server in fake.servers:
        server.shutdown()


# what one look sees


def test_services_are_read_from_all_three_pages(traya):
    traya.accepted.update(metric=10, log=5)
    traya.written["metrics.events"] = 7
    traya.counters[LOSSES[1]] = 1
    seen = pipeline.observe_services("127.0.0.1")
    assert seen.arrived == {("stream-processor", t): n for t, n in zip(TOPICS, (10, 5, 0))}
    # one dead letter could belong to any topic
    assert seen.done == {("stream-processor", t): n for t, n in zip(TOPICS, (8, 1, 1))}
    assert seen.counters == dict.fromkeys(LOSSES + REPORTED, 0) | {LOSSES[1]: 1, DEGRADED: 0}
    assert len(seen.started) == 3
    assert seen.at_ms <= seen.until_ms


@pytest.mark.parametrize("name", LOSSES + REPORTED)
def test_a_missing_counter_is_an_error_and_not_zero(traya, name):
    del traya.counters[name]
    with pytest.raises(KeyError, match=name):
        pipeline.observe_services("127.0.0.1")


def test_a_missing_topic_label_is_an_error(traya):
    del traya.written["traces.events"]
    with pytest.raises(KeyError, match="traces.events"):
        pipeline.observe_services("127.0.0.1")


def test_offsets_are_kept_per_partition(traya):
    traya.offsets["stream-processor"] += [["metrics.events", 1, "-", 5]]
    traya.offsets["stream-processor"][0] = ["metrics.events", 0, 90, 100]
    traya.write_offsets()
    seen = pipeline.observe_kafka("kafka")
    assert (seen.done[(*KEY, "0")], seen.arrived[(*KEY, "0")]) == (90, 100)
    assert (seen.done[(*KEY, "1")], seen.arrived[(*KEY, "1")]) == (0, 5)
    assert ("intelligence-rca", "incidents.events", "0") in seen.arrived
    assert seen.lag() == 15


@pytest.mark.parametrize("group", ["stream-processor", "intelligence-rca"])
def test_a_group_without_its_topic_is_an_error(traya, group):
    traya.offsets[group].pop()
    traya.write_offsets()
    with pytest.raises(ValueError, match=group):
        pipeline.observe_kafka("kafka")


def test_a_sample_is_stamped_after_its_last_read(traya, monkeypatch):
    get = pipeline.requests.get

    def slow(*args, **kwargs):
        time.sleep(0.05)
        return get(*args, **kwargs)

    monkeypatch.setattr(pipeline.requests, "get", slow)
    seen = pipeline.observe_services("127.0.0.1")
    assert seen.until_ms - seen.at_ms >= 150


# judging samples


def test_lag_is_the_age_of_the_oldest_unread_record():
    # ten records a second; at 40 s the consumer is at 105, which arrived at 10.5 s
    steady = [sample(t * 1000, t * 10, t * 10) for t in (0, 10)]
    on_time = watch(*steady, sample(20_000, 100, 200), sample(30_000, 105, 300))
    assert on_time.breaches == []
    late = watch(*steady, sample(20_000, 100, 200), sample(30_000, 100, 300), sample(41_000, 105, 410))
    [breach] = late.breaches
    assert "behind on metrics.events" in breach["reason"]
    assert (breach["from_ms"], breach["to_ms"]) == (0, 41_000)
    assert late.max_behind_s == 30.5


def test_lag_is_in_simulated_seconds():
    moving = [sample(0), sample(1000, 0, 10), sample(2100, 0, 20)]
    assert watch(*moving).breaches == []
    assert len(watch(*moving, speed=20).breaches) == 1


def test_records_from_before_the_run_are_not_lag():
    assert watch(sample(0, 500, 90), sample(10_000, 510, 100), sample(60_000, 520, 110)).breaches == []


def test_counts_from_before_the_run_do_not_hide_lag():
    assert len(watch(sample(0, 500, 500), sample(10_000, 500, 600), sample(60_000, 500, 600)).breaches) == 1


def test_a_stuck_partition_is_not_hidden_by_a_busy_one():
    def both(at_ms, stuck_end):
        busy, stuck = (*KEY, "0"), (*KEY, "1")
        n = at_ms * 100
        return Sample(at_ms, at_ms, {busy: n, stuck: stuck_end}, {busy: n, stuck: 0})

    watched = watch(both(0, 0), both(15_000, 5), both(60_000, 5))
    assert reasons(watched) == ["stream-processor more than 30 s behind on metrics.events/1"]


def test_one_new_record_on_a_quiet_partition_is_looked_at_again():
    # it may have arrived at any time since the last look, so this alone proves nothing
    watched = watch(sample(0), sample(60_000, 0, 1))
    assert watched.breaches == [] and watched.unsure
    watched = watch(sample(0), sample(60_000, 0, 1), sample(62_000, 1, 1))
    assert watched.breaches == [] and not watched.unsure


def test_lag_of_the_analysis_group_is_trayas_own():
    key = ("intelligence-rca", "incidents.events", "0")
    assert watch(sample(0, key=key), sample(10_000, 0, 1, key), sample(90_000, 0, 1, key)).breaches == []


@pytest.mark.parametrize("name", LOSSES)
def test_any_loss_is_a_breach(name):
    watched = watch(sample(0, **{name: 1}), sample(50_000, **{name: 1}), sample(60_000, **{name: 2}))
    assert watched.breaches == [{"from_ms": 20_000, "to_ms": 60_000, "reason": f"{name} rose"}]


def test_trayas_own_failures_are_no_breach():
    assert watch(sample(0), sample(1000, **{REPORTED[0]: 3})).breaches == []


def test_everything_after_a_restart_is_suspect():
    def restarted(at_ms):
        return Sample(at_ms, at_ms, started={"8082": 2})

    first = Sample(0, 0, started={"8082": 1})
    [breach] = watch(first, restarted(10_000), restarted(20_000)).breaches
    assert "restarted" in breach["reason"] and breach["to_ms"] == 20_000


def test_the_window_of_a_breach_ends_after_the_last_read():
    slow = Sample(10_000, 14_000, {KEY: 0}, {KEY: 0}, {LOSSES[0]: 1})
    assert watch(sample(0, **{LOSSES[0]: 0}), slow).breaches[0]["to_ms"] == 14_000


def test_a_partition_that_disappears_is_an_error():
    assert "ValueError" in reasons(watch(sample(0), Sample(1000, 1000, {}, {})))[0]


# watching over time


def running(look, interval_s=0.02, **kwargs):
    watched = Watch(look, 1, interval_s, **kwargs)
    watched.start()
    return watched


def now_sample(**counters):
    return sample(time.time_ns() // 1_000_000, **counters)


@pytest.mark.parametrize("error", [OSError("no docker"), RuntimeError("anything")])
def test_a_failing_look_is_a_breach_and_watching_goes_on(error):
    looks = []

    def look():
        looks.append(1)
        if len(looks) == 3:
            raise error
        return now_sample()

    watched = running(look)
    time.sleep(0.3)
    watched.stop()
    assert len(looks) > 4
    assert type(error).__name__ in reasons(watched)[0]


def test_a_failing_callback_is_a_breach():
    def full():
        raise OSError("disk full")

    watched = running(now_sample, on_sample=full)
    time.sleep(0.1)
    watched.stop()
    assert "OSError" in reasons(watched)[0]


@pytest.mark.filterwarnings("ignore::pytest.PytestUnhandledThreadExceptionWarning")
def test_a_dead_watcher_is_a_breach():
    looks = []

    def look():
        looks.append(1)
        if len(looks) == 3:
            raise SystemExit
        return now_sample()

    # so slow an interval would allow the gap itself
    watched = running(look)
    time.sleep(0.2)
    watched.interval_s = 100
    watched.stop()
    watched.check_gaps()
    assert reasons(watched) == ["pipeline watch died"]


def test_a_long_gap_between_good_looks_is_a_breach():
    regular = watch(sample(0), sample(10_000), sample(40_000))
    regular.check_gaps(until_ms=50_000)
    assert regular.breaches == []
    gap = watch(sample(0), sample(10_000), sample(41_000))
    gap.check_gaps(until_ms=50_000)
    assert gap.breaches == [{"from_ms": -20_000, "to_ms": 41_000, "reason": "pipeline not watched for a while"}]
    end = watch(sample(0), sample(10_000))
    end.check_gaps(until_ms=41_000)
    assert len(end.breaches) == 1


@pytest.fixture
def monitor(traya, monkeypatch):
    monkeypatch.setattr(pipeline, "KAFKA_EVERY_S", 0.1)
    # polls every 0.05 s
    return Monitor("kafka", "127.0.0.1", speed=200)


def test_services_are_polled_every_ten_simulated_seconds():
    assert pipeline.POLL_S <= 10


def test_a_clean_run_reports_no_breach(monitor):
    monitor.start()
    time.sleep(0.4)
    report = monitor.finish()
    assert (report["drained"], report["breaches"]) == (True, [])
    assert report["samples"]["services"] > 5 and report["samples"]["kafka"] > 3
    json.dumps(report)


def test_the_longest_detection_tick_is_reported(monitor, traya):
    assert monitor.services.first.tick_s is None
    monitor.start()
    traya.tick_s = 0.75
    time.sleep(0.2)
    # the exposed maximum fades after a few minutes
    traya.tick_s = 0.5
    time.sleep(0.2)
    assert monitor.finish()["max_tick_s"] == 0.75


def test_services_still_joining_their_groups_get_time(traya, monkeypatch):
    monkeypatch.setattr(pipeline, "START_WITHIN_S", 10)
    traya.down.add("PROCESSOR")
    threading.Timer(0.5, traya.down.clear).start()
    assert Monitor("kafka", "127.0.0.1", speed=200).services.breaches == []


def test_a_loss_in_the_middle_of_a_run_is_reported(monitor, traya):
    monitor.start()
    time.sleep(0.2)
    before = time.time_ns() // 1_000_000
    traya.counters[LOSSES[0]] += 1
    traya.counters[REPORTED[0]] += 2
    time.sleep(0.2)
    after = time.time_ns() // 1_000_000
    time.sleep(0.3)
    report = monitor.finish()
    [breach] = report["breaches"]
    assert breach["reason"] == f"{LOSSES[0]} rose"
    assert before - 1000 < breach["from_ms"] < before < breach["to_ms"] < after
    assert report["reported"][REPORTED[0]] == 2


def test_a_short_stall_in_the_middle_of_a_run_is_reported(monitor, traya):
    monitor.start()
    traya.accepted["metric"] += 100
    # 80 simulated seconds
    time.sleep(0.4)
    traya.written["metrics.events"] += 100
    time.sleep(0.2)
    report = monitor.finish()
    assert "stream-processor more than 30 s behind on metrics.events" in [b["reason"] for b in report["breaches"]]
    assert report["max_behind_s"] > 30


def test_an_unreachable_service_is_reported(monitor, traya):
    monitor.start()
    traya.down.add("PROCESSOR")
    time.sleep(0.15)
    traya.down.clear()
    time.sleep(0.1)
    assert any("HTTPError" in b["reason"] for b in monitor.finish()["breaches"])


def test_a_look_that_hangs_is_reported(monitor):
    look, slow = monitor.services.look, iter([0.4])

    def hang():
        time.sleep(next(slow, 0))
        return look()

    monitor.services.look = hang
    monitor.start()
    time.sleep(0.7)
    assert "pipeline not watched for a while" in [b["reason"] for b in monitor.finish()["breaches"]]


def test_finish_waits_until_both_groups_are_drained(monitor, traya):
    traya.offsets["intelligence-rca"][0][3] = 1
    traya.write_offsets()
    monitor.start()
    assert monitor.finish(timeout_s=0.3)["drained"] is False


def test_one_empty_look_is_not_drained(monitor, traya):
    lags = iter([1, 0, 1, 0, 0])
    looks = []

    def look():
        looks.append(next(lags))
        key = (*KEY, "0")
        now = time.time_ns() // 1_000_000
        return Sample(now, now, {key: looks[-1]}, {key: 0})

    monitor.start()
    monitor.kafka.stop()
    monitor.kafka.look = look
    monitor.kafka.first.arrived, monitor.kafka.first.done = {(*KEY, "0"): 0}, {(*KEY, "0"): 0}
    assert monitor.finish()["drained"] is True
    assert looks == [1, 0, 1, 0, 0]


def test_a_run_does_not_start_behind_or_blind(traya):
    traya.offsets["stream-processor"][0][3] = 4
    traya.write_offsets()
    with pytest.raises(RuntimeError, match="drained"):
        Monitor("kafka", "127.0.0.1", speed=200)
    traya.offsets["stream-processor"][0][3] = 0
    traya.write_offsets()
    traya.down.add("GATEWAY")
    with pytest.raises(pipeline.requests.HTTPError):
        Monitor("kafka", "127.0.0.1", speed=200)


def test_a_problem_reaches_only_the_cases_it_can_have_touched():
    def cases():
        spans = {"before": (0, 50), "during": (90, 200), "after": (301, 400)}
        return [{"case_id": n, "started_ms": a, "finished_ms": b, "reasons": []} for n, (a, b) in spans.items()]

    breach = {"from_ms": 100, "to_ms": 300, "reason": "lost"}
    touched = cases()
    pipeline.invalidate(touched, {"drained": True, "breaches": [breach, breach]})
    assert [c["reasons"] for c in touched] == [[], ["lost"], []]
    for report in (None, {"drained": False, "breaches": []}):
        touched = cases()
        pipeline.invalidate(touched, report)
        assert all(c["reasons"] for c in touched)
