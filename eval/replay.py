"""Sends cases to the gateway over OTLP/HTTP on a clock the Java services share.

  replay.py env --split ci --run r1 --speed 20    prints what the services must be started with
  replay.py run --split ci --run r1 --out run.jsonl --mint 'java -cp ... com.traya.security.TokenMint {tenant}'
"""

import argparse
import hashlib
import json
import multiprocessing
import os
import subprocess
import sys
import threading
import time
from collections import Counter
from concurrent.futures import ProcessPoolExecutor, as_completed
from dataclasses import asdict, dataclass, field
from pathlib import Path

import requests
from opentelemetry.proto.collector.logs.v1.logs_service_pb2 import ExportLogsServiceResponse
from opentelemetry.proto.collector.metrics.v1.metrics_service_pb2 import ExportMetricsServiceResponse
from opentelemetry.proto.collector.trace.v1.trace_service_pb2 import ExportTraceServiceResponse

import dataset
import given
import pipeline
import split
from convert import SECOND, Export, exports
from pipeline import MAX_LAG_S

ATTEMPTS = 6
HOUR_MS = 3600 * 1000
# inside ClickHouse's 14 days, and far enough back that a run never reaches the wall clock
EARLIEST_MS, LATEST_MS = 12 * 24 * HOUR_MS, 2 * 24 * HOUR_MS


@dataclass(frozen=True)
class Clock:
    real_start_ms: int
    sim_start_ms: int
    speed: float

    @classmethod
    def from_env(cls) -> "Clock":
        env = os.environ
        return cls(
            int(env["TRAYA_CLOCK_REAL_START_MS"]),
            int(env["TRAYA_CLOCK_SIM_START_MS"]),
            float(env["TRAYA_CLOCK_SPEED"]),
        )

    def now_ns(self) -> int:
        elapsed_ns = time.time_ns() - self.real_start_ms * 1_000_000
        return self.sim_start_ms * 1_000_000 + int(elapsed_ns * self.speed)

    def seconds_until(self, sim_ns: int) -> float:
        """Real seconds."""
        return max(0.0, (sim_ns - self.now_ns()) / SECOND / self.speed)


@dataclass
class Replay:
    case_id: str
    tenant: str
    started_ms: int = 0  # real time, as is finished_ms
    finished_ms: int = 0
    sim_start_ms: int = 0  # where the first metric sample landed
    sent: int = 0
    accepted: int = 0
    rejected: int = 0
    retried: int = 0
    max_lag_s: float = 0.0  # simulated seconds
    dropped_rows: dict[str, int] = field(default_factory=dict)  # source rows without a time
    given: dict | None = None
    reasons: list[str] = field(default_factory=list)  # why the case is invalid; empty means valid


class SendError(Exception):
    pass


def tenant_of(run: str, case_id: str) -> str:
    """Opaque, because the case id names the answer, and new per run, because stores outlive a run."""
    return "eval_" + hashlib.sha256(f"{run}|{case_id}".encode()).hexdigest()[:16]


def token_of(tenant: str) -> str:
    return f"token-{tenant}"


def ledger() -> Path:
    """Remembers how far simulated time has got, since ClickHouse and Postgres outlive a run."""
    return dataset.cache_dir() / "simulated-until-ms"


def simulated_until_ms() -> int:
    return int(ledger().read_text()) if ledger().exists() else 0


def record_time(sim_ms: int) -> None:
    """Only ever forward, or a later run could land on an earlier one."""
    if sim_ms > simulated_until_ms():
        ledger().parent.mkdir(parents=True, exist_ok=True)
        ledger().write_text(str(sim_ms))


def sim_start_ms(now_ms: int) -> int:
    """After every earlier run, with an hour between."""
    start = max(now_ms - EARLIEST_MS, simulated_until_ms() + HOUR_MS)
    if start > now_ms - LATEST_MS:
        raise SystemExit(f"earlier runs used up the simulated time: empty the stores, then delete {ledger()}")
    return start


def _rejected(path: str, body: bytes) -> int:
    if path == "/v1/metrics":
        return ExportMetricsServiceResponse.FromString(body).partial_success.rejected_data_points
    if path == "/v1/logs":
        return ExportLogsServiceResponse.FromString(body).partial_success.rejected_log_records
    return ExportTraceServiceResponse.FromString(body).partial_success.rejected_spans


def send(session: requests.Session, url: str, export: Export, result: Replay) -> None:
    """Retries only 429, which means nothing was taken.

    After a 503 or a broken connection part of the batch may be in Kafka, and sending it again
    would put those samples into the detector windows twice.
    """
    result.sent += export.points
    for attempt in range(ATTEMPTS):
        if attempt:
            result.retried += export.points
            time.sleep(0.1 * 2**attempt)
        response = session.post(url + export.path, data=export.body, timeout=30)
        if response.status_code == 429:
            continue
        if response.status_code != 200:
            raise SendError(f"gateway answered {response.status_code}")
        rejected = _rejected(export.path, response.content)
        result.rejected += rejected
        result.accepted += export.points - rejected
        return
    raise SendError("gateway kept shedding")


def replay(case_id: str, run: str, clock: Clock, urls: tuple[str, str], batch_s: int, jwt: str) -> Replay:
    """`urls` are the gateway and the intelligence service."""
    gateway, intelligence = urls
    result = Replay(case_id, tenant_of(run, case_id), started_ms=time.time_ns() // 1_000_000)
    case = dataset.load(case_id)
    metrics = case.metrics()
    # a little ahead of now, so the first exports are built in time
    sim_start_s = clock.now_ns() // SECOND + 1 + int(clock.speed)
    result.sim_start_ms = sim_start_s * 1000
    fault_s = sim_start_s + case.inject_time - int(metrics.times[0])


    def since_fault_s():
        return round(clock.now_ns() / SECOND - fault_s, 1)

    def ask(symptom):
        result.given = given.ask(intelligence, jwt, *symptom, fault_s * 1000, since_fault_s)

    asking = None
    try:
        symptom = given.symptom(case.dataset, metrics.columns)
        asking = threading.Timer(clock.seconds_until((fault_s + given.ASK_AFTER_S) * SECOND), ask, [symptom])
        asking.start()
    except given.NoSymptomError as e:
        result.given = {"symptom": None, "ranking": [], "status": "no_symptom", "error": str(e)}
    dropped = Counter()
    try:
        with requests.Session() as session:
            session.headers["Content-Type"] = "application/x-protobuf"
            session.headers["Authorization"] = f"Bearer {token_of(result.tenant)}"
            for export in exports(case, metrics, sim_start_s * SECOND, batch_s, dropped):
                time.sleep(clock.seconds_until(export.due))
                send(session, gateway, export, result)
                result.max_lag_s = max(result.max_lag_s, (clock.now_ns() - export.due) / SECOND)
    except (requests.RequestException, SendError) as e:
        if asking:
            asking.cancel()
        result.reasons.append(f"sending failed: {e!r}")
    if asking:
        asking.join()
    result.dropped_rows = dict(dropped)
    if result.rejected:
        result.reasons.append(f"{result.rejected} points rejected")
    if result.max_lag_s > MAX_LAG_S:
        result.reasons.append(f"sending fell {result.max_lag_s:.0f} s behind")
    result.finished_ms = time.time_ns() // 1_000_000
    return result


def replay_all(case_ids: list[str], run: str, clock: Clock, urls, batch_s: int, workers: int, jwts: dict[str, str]):
    """Yields each case as it ends. One that breaks in an unforeseen way is invalid, the rest go on."""
    started = time.time_ns() // 1_000_000
    # processes because building protobuf messages holds the interpreter lock
    with ProcessPoolExecutor(workers, mp_context=multiprocessing.get_context("spawn")) as pool:
        futures = {pool.submit(replay, c, run, clock, urls, batch_s, jwts[c]): c for c in case_ids}
        for future in as_completed(futures):
            try:
                yield future.result()
            except Exception as e:
                finished = time.time_ns() // 1_000_000
                case_id = futures[future]
                yield Replay(case_id, tenant_of(run, case_id), started, finished, reasons=[f"replay broke: {e!r}"])


def watch(clock: Clock, container: str, host: str) -> pipeline.Monitor:
    return pipeline.Monitor(container, host, clock.speed, lambda: record_time(clock.now_ns() // 1_000_000))


def write_run(path: str, header: dict, results, finish) -> None:
    """JSON lines: the header, each case when it ends, and what the pipeline watch found."""
    with open(path, "x") as out:
        for line in _lines(header, results, finish):
            out.write(json.dumps(line) + "\n")
            out.flush()


def _lines(header, results, finish):
    yield {"run": header}
    for result in results:
        yield {"case": asdict(result)}
    yield {"pipeline": finish()}


def commit() -> str:
    command = ["git", "describe", "--always", "--dirty"]
    return subprocess.run(command, cwd=Path(__file__).parent, capture_output=True, text=True).stdout.strip()


def shard(text: str) -> tuple[int, int]:
    index, count = map(int, text.split("/"))
    if not 1 <= index <= count:
        raise ValueError(text)
    return index, count


def select(args) -> list[str]:
    index, count = args.shard
    # sorted by dataset, so every n-th case shares out each dataset evenly
    ids = sorted(split.load()[args.split])[index - 1 :: count]
    chosen = [c for c in ids if not args.datasets or c.split("/")[0] in args.datasets]
    unavailable = [c for c in chosen if c in dataset.UNAVAILABLE]
    if unavailable:
        print(f"{len(unavailable)} cases are left out, see UNAVAILABLE in dataset.py", file=sys.stderr)
    return [c for c in chosen if c not in unavailable]


def add_selection(parser: argparse.ArgumentParser, split_required: bool = True) -> None:
    parser.add_argument("--split", required=split_required, choices=["ci", "development", "heldout"])
    parser.add_argument("--datasets", nargs="*", choices=dataset.DATASETS)
    parser.add_argument("--shard", type=shard, default=(1, 1), metavar="I/N", help="one of N parts, from 1/N to N/N")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    add_selection(commands.add_parser("download"))
    env_parser, run_parser = commands.add_parser("env"), commands.add_parser("run")
    for sub in (env_parser, run_parser):
        add_selection(sub)
        sub.add_argument("--run", required=True, help="name of this run, part of every tenant id")
    env_parser.add_argument("--speed", type=float, default=1)
    run_parser.add_argument("--host", default="localhost")
    run_parser.add_argument("--kafka", default="traya-kafka-1", help="Kafka container")
    run_parser.add_argument("--mint", help="command that prints a JWT; {tenant} is filled in")
    run_parser.add_argument("--batch", type=int, default=5, help="simulated seconds per export")
    run_parser.add_argument("--workers", type=int, default=4)
    run_parser.add_argument("--out", required=True)
    args = parser.parse_args()
    cases = select(args)
    if not cases:
        parser.error("no case selected")
    if args.command == "download":
        dataset.download(cases)
    elif args.command == "env":
        now = time.time_ns() // 1_000_000
        start = sim_start_ms(now)
        record_time(start)
        tenants = [tenant_of(args.run, c) for c in cases]
        print(f"TRAYA_CLOCK_REAL_START_MS={now}")
        print(f"TRAYA_CLOCK_SIM_START_MS={start}")
        print(f"TRAYA_CLOCK_SPEED={args.speed:g}")
        print("TRAYA_INGEST_TOKENS=" + ",".join(f"{token_of(t)}={t}" for t in tenants))
    else:
        clock = Clock.from_env()
        dataset.download(cases)
        jwts = {c: given.jwt_for(tenant_of(args.run, c), args.mint) for c in cases}
        monitor = watch(clock, args.kafka, args.host)
        monitor.start()

        def finish():
            # the last cases' incidents may be analysed for another two minutes of their time
            time.sleep((given.ASK_AFTER_S + 30) / clock.speed)
            return monitor.finish()

        header = {
            "name": args.run,
            "split": args.split,
            "shard": "{}/{}".format(*args.shard),
            "commit": commit(),
            "dataset_version": dataset.VERSION,
            "workers": args.workers,
            "batch_s": args.batch,
            "clock": asdict(clock),
        }
        urls = (f"http://{args.host}:8085", f"http://{args.host}:8083")
        write_run(
            args.out, header, replay_all(cases, args.run, clock, urls, args.batch, args.workers, jwts), finish
        )
