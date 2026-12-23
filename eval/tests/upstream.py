"""Regenerates upstream_ranks.json with RCAEval's own code; needs pandas, scikit-learn and its checkout.

  PYTHONPATH=<rcaeval checkout>:. python tests/upstream.py

The lines before each method call are the ones in RCAEval's main.py.
"""

import json
from pathlib import Path

import numpy as np
import pandas as pd
from RCAEval.e2e import baro, nsigma

import dataset

CASES = ("RE1-OB/cartservice_disk/1", "RE1-SS/carts_cpu/3")
LENGTH = 20


def rankings(case_id: str) -> dict[str, list[str]]:
    case = dataset.load(case_id)
    with case._open(next(m for m in dataset.METRIC_FILES if case._has(m))) as f:
        data = pd.read_csv(f)
    if "time.1" in data:
        data = data.drop(columns=["time.1"])
    data = data.loc[:, ~data.columns.str.endswith("_latency-50")]
    data = data.replace([np.inf, -np.inf], np.nan)
    data = data.ffill()
    data = data.fillna(0)
    normal_df = data[data["time"] < case.inject_time].tail(LENGTH * 60 // 2)
    anomal_df = data[data["time"] >= case.inject_time].head(LENGTH * 60 // 2)
    data = pd.concat([normal_df, anomal_df], ignore_index=True)
    data = data.rename(
        columns={c: c.replace("_latency-90", "_latency") for c in data.columns if c.endswith("_latency-90")}
    )
    name = case.dataset.lower()
    return {
        "baro": baro(data.copy(), case.inject_time, dataset=name)["ranks"],
        "n_sigma": nsigma(data.copy(), case.inject_time, dataset=name)["ranks"],
    }


if __name__ == "__main__":
    ranks = {case_id: rankings(case_id) for case_id in CASES}
    Path(__file__).with_name("upstream_ranks.json").write_text(json.dumps(ranks, indent=1) + "\n")
