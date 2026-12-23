"""Watches what lies behind the gateway, because a 200 there does not mean the detector saw the data."""

import re
import subprocess
import threading
import time
from dataclasses import dataclass, field

import requests

PROCESSOR, INTELLIGENCE, GATEWAY = 8082, 8083, 8085
# further behind than this, in simulated seconds, and the detector's 90 s recent window is missing a third
MAX_LAG_S = 30
POLL_S = 10  # simulated
KAFKA_EVERY_S = 15  # real, because each look starts two JVMs
DRAIN_PAUSE_S = 2
START_WITHIN_S = 60  # ready services may still be joining their consumer groups
TOPICS = {"metric": "metrics.events", "log": "logs.events", "trace": "traces.events"}
# the judged group is read last, so its offsets are as old as the sample's end says
JUDGED = "stream-processor"
GROUPS = {"intelligence-rca": ["incidents.events"], JUDGED: list(TOPICS.values())}
DEAD_LETTERS = "traya_processor_records_dlq_total"
# any increase means detector windows or stored telemetry are incomplete
LOSSES = ("traya_processor_window_write_failures_total", DEAD_LETTERS)
# Traya's own failures: reported, but they count against it instead of excusing the case
REPORTED = (
    "traya_detection_failures_total",
    "traya_rca_analyses_skipped_total",
    "traya_gateway_signals_shed_total",
)
DEGRADED = "traya_correlation_degraded_total"  # reported too, but absent until it first happens


@dataclass
class Sample:
    at_ms: int  # before the first read
    until_ms: int  # after the last
    # records per (group, topic) or (group, topic, partition)
    arrived: dict[tuple, float] = field(default_factory=dict)
    done: dict[tuple, float] = field(default_factory=dict)
    counters: dict[str, float] = field(default_factory=dict)
    started: dict[str, float] = field(default_factory=dict)  # process start time per port
    tick_s: float | None = None  # longest recent detection tick, absent until the first one ends

    def lag(self) -> float:
        return sum(self.arrived[key] - self.done[key] for key in self.arrived)


def now_ms() -> int:
    return time.time_ns() // 1_000_000


def counter(page: str, name: str, **labels) -> float:
    """Summed over the labels not given. A counter that is not there is an error, never zero."""
    wanted = [f'{key}="{value}"' for key, value in labels.items()]
    found = [
        float(value)
        for have, value in re.findall(rf"^{name}(?:\{{(.*)\}})? (\S+)$", page, re.M)
        if all(label in have.split(",") for label in wanted)
    ]
    if not found:
        raise KeyError(" ".join([name, *wanted]))
    return sum(found)


def longest_tick(page: str) -> float | None:
    timers = re.findall(r"^tasks_scheduled_execution_seconds_max\{(.*)\} (\S+)$", page, re.M)
    return max((float(value) for labels, value in timers if 'DetectionLoop"' in labels), default=None)


def observe_services(host: str) -> Sample:
    at_ms, pages = now_ms(), {}
    # the consumer before the gateway: the other way round hides what arrives in between
    for port in (PROCESSOR, GATEWAY, INTELLIGENCE):
        response = requests.get(f"http://{host}:{port}/actuator/prometheus", timeout=10)
        response.raise_for_status()
        pages[port] = response.text
    until_ms, everything = now_ms(), "\n".join(pages.values())
    counters = {name: counter(everything, name) for name in LOSSES + REPORTED}
    counters[DEGRADED] = counter(everything, DEGRADED) if DEGRADED in everything else 0
    arrived, done = {}, {}
    for kind, topic in TOPICS.items():
        arrived[JUDGED, topic] = counter(pages[GATEWAY], "traya_gateway_signals_accepted_total", type=kind)
        written = counter(pages[PROCESSOR], "traya_processor_records_written_total", topic=topic)
        # dead letters do not name their topic, so each is taken as consumed on all of them
        done[JUDGED, topic] = written + counters[DEAD_LETTERS]
    started = {str(port): counter(page, "process_start_time_seconds") for port, page in pages.items()}
    return Sample(at_ms, until_ms, arrived, done, counters, started, longest_tick(pages[INTELLIGENCE]))


def observe_kafka(container: str) -> Sample:
    at_ms, arrived, done = now_ms(), {}, {}
    for group, topics in GROUPS.items():
        command = ["docker", "exec", container, "/opt/kafka/bin/kafka-consumer-groups.sh"]
        command += ["--bootstrap-server", "localhost:9092", "--describe", "--group", group]
        text = subprocess.run(command, capture_output=True, text=True, check=True, timeout=60).stdout
        for topic, partition, committed, end in parse_offsets(text):
            done[group, topic, partition], arrived[group, topic, partition] = committed, end
        missing = set(topics) - {topic for g, topic, _ in arrived if g == group}
        if missing:
            raise ValueError(f"{group} does not consume {sorted(missing)}")
    return Sample(at_ms, now_ms(), arrived, done)


def parse_offsets(text: str) -> list[tuple[str, str, int, int]]:
    """(topic, partition, committed, end). A partition never committed is behind by all it holds."""
    header, rows = None, []
    for cells in map(str.split, text.splitlines()):
        if "CURRENT-OFFSET" in cells:
            header = cells
        elif header and len(cells) > header.index("LAG"):
            row = dict(zip(header, cells))
            committed, end = (0 if row[c] == "-" else int(row[c]) for c in ("CURRENT-OFFSET", "LOG-END-OFFSET"))
            rows.append((row["TOPIC"], row["PARTITION"], committed, end))
    return rows


def first_look(look) -> Sample:
    deadline = time.monotonic() + START_WITHIN_S
    while True:
        try:
            return look()
        except Exception:
            if time.monotonic() >= deadline:
                raise
        time.sleep(1)


class Watch(threading.Thread):
    """Looks at regular intervals and keeps the span of real time each problem can have affected."""

    def __init__(self, look, speed: float, interval_s: float, on_sample=lambda: None):
        super().__init__(daemon=True)
        self.look, self.speed, self.interval_s, self.on_sample = look, speed, interval_s, on_sample
        self.breaches: list[dict] = []
        self.max_behind_s = 0.0
        self.unsure = False  # possibly behind, which another look soon will settle
        self.ended = threading.Event()
        self.completed = False
        self.first = first_look(look)
        self.good = [self.first]

    def step(self) -> Sample | None:
        # a record lost now may have been sent up to the allowed lag before the last good look
        since = self.good[-1].at_ms - self._real_ms(MAX_LAG_S)
        try:
            sample = self.look()
            self._judge(sample, since)
            self.good.append(sample)
            self.on_sample()
        except Exception as e:
            self._breach(since, now_ms(), f"pipeline not observable: {type(e).__name__}", detail=str(e)[:300])
            return None
        return sample

    def run(self):
        due = time.monotonic() + self.interval_s
        while not self.ended.wait(max(0, due - time.monotonic())):
            self.step()
            due = max(due, time.monotonic() - self.interval_s) + self.interval_s
            if self.unsure:
                due = min(due, time.monotonic() + 1)
        self.completed = True

    def stop(self) -> None:
        self.ended.set()
        self.join(120)
        if not self.completed:
            self._breach(self.good[-1].at_ms - self._real_ms(MAX_LAG_S), now_ms(), "pipeline watch died")

    def check_gaps(self, until_ms: int | None = None) -> None:
        """Nothing is known about a time without good samples, whatever the reason."""
        ends = [s.until_ms for s in self.good[1:]] + [until_ms or now_ms()]
        for sample, end in zip(self.good, ends):
            if end - sample.until_ms > 3 * self.interval_s * 1000:
                since = sample.at_ms - self._real_ms(MAX_LAG_S)
                self._breach(since, end, "pipeline not watched for a while")

    def _real_ms(self, simulated_s: float) -> int:
        return int(simulated_s * 1000 / self.speed)

    def _breach(self, from_ms: int, to_ms: int, reason: str, **detail) -> None:
        for known in self.breaches:
            if known["reason"] == reason and from_ms <= known["to_ms"]:
                known["from_ms"], known["to_ms"] = min(from_ms, known["from_ms"]), max(to_ms, known["to_ms"])
                return
        self.breaches.append({"from_ms": from_ms, "to_ms": to_ms, "reason": reason, **detail})

    def _judge(self, sample: Sample, since: int) -> None:
        if sample.arrived.keys() != self.first.arrived.keys():
            raise ValueError("topics or partitions changed")
        for name in LOSSES:
            if name in self.first.counters and sample.counters[name] > self.good[-1].counters[name]:
                self._breach(since, sample.until_ms, f"{name} rose")
        # its counters began again at zero, so nothing after this can be compared with the first look
        if sample.started != self.first.started:
            self._breach(since, sample.until_ms, "a service restarted")
            return
        self.unsure = False
        for key in sample.arrived:
            if key[0] != JUDGED:
                continue
            at_least, likely = self._behind_s(key, sample)
            if likely <= MAX_LAG_S:
                self.max_behind_s = max(self.max_behind_s, likely)
            elif at_least <= MAX_LAG_S - POLL_S:
                self.unsure = True
            else:
                self.max_behind_s = max(self.max_behind_s, likely)
                where = "/".join(key[1:])
                reason = f"{JUDGED} more than {MAX_LAG_S} s behind on {where}"
                self._breach(min(since, sample.until_ms - self._real_ms(likely)), sample.until_ms, reason)

    def _behind_s(self, key: tuple, sample: Sample) -> tuple[float, float]:
        """Simulated age of the oldest unread record: at least this, and as if arrivals were even between looks."""
        reached = sample.done[key] - self.first.done[key]
        newer = sample
        if newer.arrived[key] - self.first.arrived[key] <= reached:
            return 0, 0
        for older in reversed(self.good):
            had = older.arrived[key] - self.first.arrived[key]
            if had <= reached:
                break
            newer = older
        share = (reached - had) / (newer.arrived[key] - older.arrived[key]) if had <= reached else 0
        arrived_ms = older.until_ms + share * (newer.until_ms - older.until_ms)
        return tuple((sample.until_ms - t) / 1000 * self.speed for t in (newer.until_ms, arrived_ms))


class Monitor:
    """Often over HTTP, per topic, and more slowly per partition with Kafka's own tool."""

    def __init__(self, container: str, host: str, speed: float, on_sample=lambda: None):
        self.kafka = Watch(lambda: observe_kafka(container), speed, KAFKA_EVERY_S)
        # both kinds of lag are counted from the first look
        if self.kafka.first.lag():
            raise RuntimeError("consumers have not drained what was there before the run")
        self.services = Watch(lambda: observe_services(host), speed, POLL_S / speed, on_sample)

    def start(self) -> None:
        self.kafka.start()
        self.services.start()

    def finish(self, timeout_s: float = 900) -> dict:
        """Waits for both groups to reach zero lag twice in a row, then reports."""
        self.kafka.stop()
        deadline, empty = time.monotonic() + timeout_s, 0
        while empty < 2 and time.monotonic() < deadline:
            sample = self.kafka.step()
            empty = empty + 1 if sample and sample.lag() == 0 else 0
            time.sleep(DRAIN_PAUSE_S)
        self.services.stop()
        self.services.step()
        for watch in (self.kafka, self.services):
            watch.check_gaps()
        first, last = self.services.first.counters, self.services.good[-1].counters
        return {
            "drained": empty == 2,
            "samples": {"services": len(self.services.good), "kafka": len(self.kafka.good)},
            "max_behind_s": round(max(self.kafka.max_behind_s, self.services.max_behind_s), 1),
            # real seconds; the detector pauses 15 simulated seconds between ticks
            "max_tick_s": max((s.tick_s for s in self.services.good if s.tick_s is not None), default=None),
            "breaches": self.kafka.breaches + self.services.breaches,
            "reported": {name: last[name] - first[name] for name in (*REPORTED, DEGRADED)},
        }


def invalidate(cases: list[dict], pipeline: dict | None) -> None:
    """Adds a reason to every case a pipeline problem may have touched, or to all when nobody watched."""
    for case in cases:
        if pipeline is None:
            case["reasons"].append("run ended before the pipeline was checked")
            continue
        if not pipeline["drained"]:
            case["reasons"].append("consumers never caught up")
        for breach in pipeline["breaches"]:
            if case["started_ms"] <= breach["to_ms"] and case["finished_ms"] >= breach["from_ms"]:
                case["reasons"].append(breach["reason"])
        case["reasons"] = list(dict.fromkeys(case["reasons"]))
