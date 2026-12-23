"""Asks Traya for causes at the true fault time, from the symptom an operator would see."""

import os
import shlex
import subprocess

import requests

from collect import ranking
from convert import METRIC_NAMES

# RCAEval/benchmark/sli.py: the entry service's latency, whatever the case's label says
ENTRY = {"OB": "frontend", "SS": "front-end", "TT": "ts-ui-dashboard"}
# simulated seconds after the fault
ASK_AFTER_S = 120
ANSWER_BY_S = 150


class NoSymptomError(ValueError):
    """The case records no entry latency, so there is nothing to ask about."""


def symptom(dataset_name: str, columns: list[str]) -> tuple[str, str]:
    """(service, metric name) of the entry latency."""
    service = ENTRY[dataset_name.split("-")[1]]
    for suffix in ("latency-90", "latency"):
        if f"{service}_{suffix}" in columns:
            return service, METRIC_NAMES[suffix][0]
    raise NoSymptomError(f"{dataset_name} case has no latency for its entry service {service}")


def jwt_for(tenant: str, mint: str | None) -> str:
    """From EVAL_JWT_<tenant>, else the last output line of `mint` with {tenant} filled in."""
    token = os.environ.get(f"EVAL_JWT_{tenant}")
    if token:
        return token
    if not mint:
        raise ValueError(f"set EVAL_JWT_{tenant} or pass --mint")
    command = [part.replace("{tenant}", tenant) for part in shlex.split(mint)]
    return subprocess.run(command, capture_output=True, text=True, check=True).stdout.split()[-1]


def ask(url: str, jwt: str, service: str, metric: str, onset_ms: int, since_fault_s) -> dict:
    """status is ok, empty or failed; only ok carries a ranking. `since_fault_s` reads the simulated clock."""
    entry = {"symptom": [service, metric], "ranking": [], "asked_s": since_fault_s()}
    try:
        response = requests.post(
            f"{url}/api/v1/correlate",
            json={"service": service, "signalName": metric, "onsetMillis": onset_ms},
            headers={"Authorization": f"Bearer {jwt}"},
            timeout=30,
        )
        response.raise_for_status()
        result = response.json()
        ranked = ranking(result["candidates"])
    except (requests.RequestException, KeyError, TypeError) as e:
        return entry | {"answered_s": since_fault_s(), "status": "failed", "error": repr(e)}
    entry |= {"answered_s": since_fault_s(), "degraded": result.get("degradedSources", [])}
    if entry["answered_s"] > ANSWER_BY_S:
        return entry | {"status": "failed", "error": "the answer came too late"}
    return entry | {"ranking": ranked, "status": "ok" if ranked else "empty"}
