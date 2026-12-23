"""Reads what Traya stored for each replayed case and puts it on the case's own time axis."""

import argparse
import json
import os
import subprocess
import time

from pipeline import invalidate

QUERY = """
SELECT coalesce(json_agg(json_build_object(
  'id', i.id, 'title', i.title, 'severity', i.severity, 'status', i.status,
  'onset_ms', extract(epoch FROM i.onset_at) * 1000,
  'detected_ms', extract(epoch FROM i.detected_at) * 1000,
  'services', (SELECT json_agg(json_build_object('service', s.name, 'role', r.role))
               FROM incident_services r JOIN services s ON s.id = r.service_id WHERE r.incident_id = i.id),
  'events', (SELECT json_agg(json_build_object('type', e.event_type, 'service', e.service_name,
                                               'ms', extract(epoch FROM e.ts) * 1000) ORDER BY e.seq)
             FROM incident_events e WHERE e.incident_id = i.id),
  'analyses', (SELECT json_agg(json_build_object('ms', extract(epoch FROM a.created_at) * 1000,
                                                 'result', a.candidates))
               FROM analysis_results a WHERE a.incident_id = i.id)
) ORDER BY i.detected_at), '[]') FROM incidents i WHERE i.tenant_id = :'tenant';
"""


def fetch(tenant: str, container: str) -> list[dict]:
    user, database = os.environ.get("POSTGRES_USER", "traya"), os.environ.get("POSTGRES_DB", "traya")
    command = ["docker", "exec", "-i", container, "psql", "-U", user, "-d", database]
    command += ["-qAt", "-v", "ON_ERROR_STOP=1", "-v", f"tenant={tenant}"]
    done = subprocess.run(command, input=QUERY, capture_output=True, text=True, check=True)
    return json.loads(done.stdout)


def ranking(candidates: list[dict]) -> list[list]:
    """[service, metric name or None] in ranked order, from RcaResult or CorrelationResult candidates."""
    entries = []
    for item in candidates:
        candidate = item.get("scored", item)["candidate"]
        # a metric candidate's ref is "service:metric"
        metric = candidate["ref"].split(":", 1)[1] if candidate["type"] == "METRIC" else None
        entries.append([candidate["service"], metric])
    return entries


def on_case_time(incident: dict, sim_start_ms: int, real_start_ms: int) -> dict:
    """Times as seconds since the case's first sample, analyses oldest first."""

    def offset(ms):
        return (ms - sim_start_ms) / 1000

    # simulated time stays days behind the wall clock for the whole run
    if not sim_start_ms <= incident["detected_ms"] < real_start_ms:
        raise ValueError(f"{incident['id']} was not detected on the shared clock")
    analyses = [
        {
            "at_s": offset(a["ms"]),
            "engine_version": a["result"]["engineVersion"],
            "label": a["result"]["confidenceLabel"],
            "ranking": ranking(a["result"]["candidates"]),
        }
        for a in incident["analyses"] or []
    ]
    return {
        "id": incident["id"],
        "onset_s": offset(incident["onset_ms"]),
        "detected_s": offset(incident["detected_ms"]),
        "severity": incident["severity"],
        "services": incident["services"] or [],
        "events": [{"type": e["type"], "service": e["service"], "s": offset(e["ms"])} for e in incident["events"] or []],
        "analyses": sorted(analyses, key=lambda a: a["at_s"]),
    }


def read_run(path: str) -> tuple[dict, list[dict], dict | None]:
    """(header, cases, pipeline); no pipeline when the run was cut short."""
    with open(path) as f:
        lines = [json.loads(line) for line in f]
    cases = [line["case"] for line in lines if "case" in line]
    return lines[0]["run"], cases, lines[-1].get("pipeline")


def collect(path: str, read) -> dict:
    """`read` maps a tenant to its incident rows."""
    run, cases, pipeline = read_run(path)
    invalidate(cases, pipeline)
    for case in cases:
        # a case that broke before its first sample has no time axis
        rows = read(case["tenant"]) if case["sim_start_ms"] else []
        case["incidents"] = [on_case_time(r, case["sim_start_ms"], run["clock"]["real_start_ms"]) for r in rows]
    return {"run": run, "pipeline": pipeline, "collected_ms": time.time_ns() // 1_000_000, "cases": cases}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", help="file written by replay.py run")
    parser.add_argument("--container", default="traya-postgres-1")
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    collected = collect(args.run, lambda tenant: fetch(tenant, args.container))
    with open(args.out, "w") as f:
        json.dump(collected, f, indent=1)
    print(f"{sum(len(c['incidents']) for c in collected['cases'])} incidents in {len(collected['cases'])} cases")
