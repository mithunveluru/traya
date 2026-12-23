"""RCAEval from its authors' Hugging Face copy, pinned to one revision and read one case at a time.

Run as a script to rebuild checksums.json from the file listing; no case file is opened for that.
"""

import functools
import hashlib
import json
import os
import re
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from typing import NamedTuple

import numpy as np
import pyarrow.parquet as pq
import requests

REPOSITORY = "datasets/phamquiluan/RCAEval"
REVISION = "8b6c06a7a15bcecdbf70b611a13b789c5925dc17"
VERSION = f"huggingface:{REPOSITORY}@{REVISION}"
URL = f"https://huggingface.co/{REPOSITORY}/resolve/{REVISION}/"
LISTING = f"https://huggingface.co/api/{REPOSITORY}/tree/{REVISION}?recursive=true"
DATASETS = ("RE1-OB", "RE1-SS", "RE1-TT", "RE2-OB", "RE2-SS", "RE2-TT", "RE3-OB", "RE3-SS", "RE3-TT")
FILES = ("inject_time.txt", "metrics.parquet", "logs.parquet", "traces.parquet")
# enough to know the truth and run the baselines
SCORING_FILES = ("inject_time.txt", "metrics.parquet")
# per case folder and file: size, and SHA-256, or the git blob SHA-1 where the host has no SHA-256
CHECKSUMS = Path(__file__).with_name("checksums.json")
_RENUMBERED = "this copy renumbered the runs of a rerun batch, and its listing does not say which run is which"
UNAVAILABLE = {
    "RE3-TT/ts-route-service_f3_1/1": _RENUMBERED,
    "RE3-TT/ts-route-service_f3_1/2": _RENUMBERED,
    "RE3-TT/ts-route-service_f3_1/3": _RENUMBERED,
}
THREADS = 4
ATTEMPTS = 5


class UnavailableError(ValueError):
    """The pinned copy does not hold this case under a name that identifies it."""


class Metrics(NamedTuple):
    columns: list[str]
    times: np.ndarray  # whole Unix seconds, one per row
    values: np.ndarray  # rows by columns, NaN where the cell is blank
    dropped: int = 0  # source rows without a time


@dataclass(frozen=True)
class Case:
    id: str
    files: dict[str, Path]  # those the case has, downloaded or not

    @property
    def dataset(self) -> str:
        return self.id.split("/")[0]

    @property
    def service(self) -> str:
        return self.id.split("/")[1].split("_")[0]

    @property
    def fault(self) -> str:
        return self.id.split("/")[1].split("_")[1]

    @property
    def indicator(self) -> str | None:
        """fault_to_indicator in RCAEval/benchmark/scoring.py: RE1 has no disk metric."""
        if self.fault in ("cpu", "mem", "socket"):
            return self.fault
        if self.fault in ("delay", "loss"):
            return "latency"
        if self.fault == "disk":
            return "latency" if self.dataset.startswith("RE1") else "diskio"
        return None

    @functools.cached_property
    def inject_time(self) -> int:
        return int(self.files["inject_time.txt"].read_text())

    def metrics(self) -> Metrics:
        """Rows without a time are dropped and counted."""
        table = pq.read_table(self.files["metrics.parquet"])
        timed = table.filter(table["time"].is_valid())
        columns = [name for name in table.column_names if name != "time"]
        values = np.column_stack([timed[name].to_numpy() for name in columns])
        return Metrics(columns, timed["time"].to_numpy(), values, len(table) - len(timed))

    def logs(self):
        return self._rows("logs.parquet")

    def traces(self):
        return self._rows("traces.parquet")

    def _rows(self, name: str):
        """Every cell as text, blank where it is null."""
        if name in self.files:
            with pq.ParquetFile(self.files[name]) as file:
                for batch in file.iter_batches(8192):
                    columns = [["" if v is None else str(v) for v in column.to_pylist()] for column in batch.columns]
                    for row in zip(*columns):
                        yield dict(zip(batch.schema.names, row))


def cache_dir() -> Path:
    return Path(os.environ.get("EVAL_DATA", "~/.cache/traya-eval")).expanduser()


@functools.cache
def checksums() -> dict[str, dict[str, list]]:
    return json.loads(CHECKSUMS.read_text())["cases"]


def folder_of(case_id: str) -> str:
    """RE1-OB/adservice_cpu/1 is re1ob_adservice_cpu_1 there."""
    if case_id in UNAVAILABLE:
        raise UnavailableError(f"{case_id}: {UNAVAILABLE[case_id]}")
    name, fault, run = case_id.split("/")
    return f"{name.replace('-', '').lower()}_{fault}_{run}"


def pinned(case_id: str) -> dict[str, list]:
    """Size and checksum of each file the case has."""
    return checksums()[folder_of(case_id)]


def _path(case_id: str, name: str) -> Path:
    return cache_dir() / f"rcaeval-{REVISION[:12]}" / folder_of(case_id) / name


def load(case_id: str) -> Case:
    """Does not download; reading a file that was not downloaded is an error."""
    return Case(case_id, {name: _path(case_id, name) for name in pinned(case_id)})


def download(case_ids: list[str], names: tuple[str, ...] = FILES) -> None:
    """Fetches what is not in the cache yet."""
    wanted = [(c, name) for c in case_ids for name in pinned(c) if name in names and not _path(c, name).exists()]
    with requests.Session() as session, ThreadPoolExecutor(THREADS) as pool:
        for _ in pool.map(lambda file: _fetch(session, *file), wanted):
            pass


def _fetch(session: requests.Session, case_id: str, name: str) -> None:
    body = _get(session, f"{URL}{folder_of(case_id)}/{name}").content
    size, digest = pinned(case_id)[name]
    found = hashlib.sha256(body) if len(digest) == 64 else hashlib.sha1(b"blob %d\0" % len(body) + body)
    if (len(body), found.hexdigest()) != (size, digest):
        raise ValueError(f"{case_id}/{name}: size or checksum does not match checksums.json")
    path = _path(case_id, name)
    path.parent.mkdir(parents=True, exist_ok=True)
    # only a verified and complete file ever gets the final name
    part = path.with_suffix(".part")
    part.write_bytes(body)
    part.rename(path)


def _get(session: requests.Session, url: str) -> requests.Response:
    """Asks again only when the host is busy, and not before the time it names."""
    for attempt in range(ATTEMPTS):
        response = session.get(url, timeout=120)
        if response.status_code != 429 and response.status_code < 500 or attempt == ATTEMPTS - 1:
            break
        after = response.headers.get("Retry-After", "")
        window = re.search(r"\bt=(\d+)", response.headers.get("RateLimit", ""))
        time.sleep(1 + (int(after) if after.isdigit() else int(window[1]) if window else 30))
    response.raise_for_status()
    return response


def listed() -> dict[str, dict[str, list]]:
    """What checksums.json holds, from the host's listing."""
    cases, url = {}, LISTING
    with requests.Session() as session:
        while url:
            response = _get(session, url)
            for entry in response.json():
                folder, _, name = entry["path"].partition("/")
                if name in FILES:
                    cases.setdefault(folder, {})[name] = [entry["size"], entry.get("lfs", entry)["oid"]]
            url = response.links.get("next", {}).get("url")
    return cases


if __name__ == "__main__":
    lines = ",\n".join(f"{json.dumps(folder)}: {json.dumps(files)}" for folder, files in sorted(listed().items()))
    CHECKSUMS.write_text(f'{{"revision": "{REVISION}", "cases": {{\n{lines}\n}}}}\n')
