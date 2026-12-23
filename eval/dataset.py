"""RCAEval (Zenodo record 14590730) as pinned archives and lazily read cases."""

import argparse
import csv
import functools
import hashlib
import io
import os
import re
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import NamedTuple

import numpy as np
import requests

VERSION = "zenodo:14590730"
URL = "https://zenodo.org/api/records/14590730/files/{}.zip/content"
MANIFEST = {
    "RE1-OB": ("47cce26ed24140e8974e68f9db2a5e9c", 30966778),
    "RE1-SS": ("d2b15cbd3bb3cf6ec5f3cc65f7fac225", 79089075),
    "RE1-TT": ("48a26925ce47fd4bcfbedbae4f31475b", 279663965),
    "RE2-OB": ("b9e23f8842c404b396ffd2becff15de4", 1191025569),
    "RE2-SS": ("bd747a8fc7c5be00c613e13fbf9dd74b", 245629018),
    "RE2-TT": ("a7fbcd1ada406067dcc50771ae398408", 2801345134),
    "RE3-OB": ("96947589084348f9d12cba370313458e", 190838064),
    "RE3-SS": ("467964eddb2a4fef4d6486c4679e749b", 101485651),
    "RE3-TT": ("ae1eb5906fb4d13a16a6a5e58faaf30b", 241715689),
}
# the file the benchmark itself scores, in its order of preference
METRIC_FILES = ("simple_data.csv", "data.csv", "simple_metrics.csv")

csv.field_size_limit(1 << 24)


class Metrics(NamedTuple):
    columns: list[str]
    times: np.ndarray  # whole Unix seconds, one per row
    values: np.ndarray  # rows by columns, NaN where the cell is blank
    dropped: int = 0  # source rows without a time


@dataclass(frozen=True)
class Case:
    id: str
    archive: zipfile.ZipFile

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
        return int(self.archive.read(f"{self.id}/inject_time.txt"))

    def metrics(self) -> Metrics:
        name = next(m for m in METRIC_FILES if self._has(m))
        with self._open(name) as f:
            return parse_metrics(f)

    def logs(self):
        return self._rows("logs.csv")

    def traces(self):
        return self._rows("traces.csv")

    def _has(self, name: str) -> bool:
        return f"{self.id}/{name}" in self.archive.NameToInfo

    def _open(self, name: str):
        return io.TextIOWrapper(self.archive.open(f"{self.id}/{name}"), encoding="utf-8", errors="replace", newline="")

    def _rows(self, name: str):
        if self._has(name):
            with self._open(name) as f:
                yield from csv.DictReader(f)


def parse_metrics(lines) -> Metrics:
    """Rows without a time are dropped and counted, and a repeated `time` column is ignored."""
    reader = csv.reader(lines)
    header = next(reader)
    time_at = header.index("time")
    keep = [i for i, name in enumerate(header) if name != "time"]
    times, rows, dropped = [], [], 0
    for row in reader:
        if not row[time_at].strip():
            dropped += 1
            continue
        times.append(int(float(row[time_at])))
        rows.append(np.array([float(row[i]) if row[i].strip() else np.nan for i in keep]))
    return Metrics([header[i] for i in keep], np.array(times, dtype=np.int64), np.array(rows), dropped)


def cache_dir() -> Path:
    return Path(os.environ.get("EVAL_DATA", "~/.cache/traya-eval")).expanduser()


def download(name: str) -> Path:
    md5, size = MANIFEST[name]
    path = cache_dir() / f"{name}.zip"
    if path.exists():
        return path
    path.parent.mkdir(parents=True, exist_ok=True)
    part = path.with_suffix(".part")
    digest = hashlib.md5()
    with requests.get(URL.format(name), stream=True, timeout=60) as response, part.open("wb") as out:
        response.raise_for_status()
        for chunk in response.iter_content(1 << 20):
            digest.update(chunk)
            out.write(chunk)
    if digest.hexdigest() != md5 or part.stat().st_size != size:
        part.unlink()
        raise ValueError(f"{name}: checksum or size does not match the pinned manifest")
    # only a verified file ever gets the final name
    part.rename(path)
    return path


class _RangeFile(io.RawIOBase):
    """Just enough of a remote file for zipfile to read a listing without the archive."""

    def __init__(self, name: str):
        self.url, self.size, self.position = URL.format(name), MANIFEST[name][1], 0
        self.session = requests.Session()

    def seekable(self):
        return True

    def readable(self):
        return True

    def seek(self, offset, whence=0):
        self.position = (0, self.position, self.size)[whence] + offset
        return self.position

    def tell(self):
        return self.position

    def readinto(self, buffer):
        end = min(self.size, self.position + len(buffer))
        if self.position >= end:
            return 0
        headers = {"Range": f"bytes={self.position}-{end - 1}"}
        response = self.session.get(self.url, headers=headers, timeout=120)
        if response.status_code != 206:
            raise OSError(f"range request answered {response.status_code}")
        buffer[: len(response.content)] = response.content
        self.position += len(response.content)
        return len(response.content)


def open_remote(name: str) -> zipfile.ZipFile:
    return zipfile.ZipFile(io.BufferedReader(_RangeFile(name), 1 << 20))


@functools.cache
def open_archive(name: str) -> zipfile.ZipFile:
    return zipfile.ZipFile(download(name))


def case_ids(archive: zipfile.ZipFile) -> list[str]:
    """Runs are numbered. RE2-OB also ships a stray unpacked copy of one run, which is not a case."""
    matches = (re.fullmatch(r"(RE\d-\w\w/[^/]+/\d+)/inject_time\.txt", n) for n in archive.namelist())
    return sorted(m[1] for m in matches if m)


def load(case_id: str) -> Case:
    return Case(case_id, open_archive(case_id.split("/")[0]))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="download pinned archives into the cache")
    parser.add_argument("names", nargs="+", choices=list(MANIFEST))
    for archive_name in parser.parse_args().names:
        print(download(archive_name))
