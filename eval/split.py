"""Development and held-out sides, fixed by a salted hash before any result existed.

Run as a script to regenerate splits.json from the archive listings.
"""

import hashlib
import json
from collections import Counter, defaultdict
from pathlib import Path

import dataset

SPLITS = Path(__file__).with_name("splits.json")
SALT = "traya-eval-1"
# small archives that between them carry every signal type
CI_DATASETS = ("RE1-OB", "RE1-SS", "RE3-OB")
CI_PER_DATASET = 2


def group_of(case_id: str) -> tuple[str, str, str]:
    """(system, service, fault). RE1, RE2 and RE3 of one system share groups, and so does a rerun batch."""
    name, folder, _ = case_id.split("/")
    service, fault = folder.split("_")[:2]
    return name.split("-")[1], service, fault


def _hash(value) -> str:
    return hashlib.sha256(f"{SALT}|{value}".encode()).hexdigest()


def assign(case_ids: list[str]) -> dict[str, list[str]]:
    """Each group in hash order joins the side that is shorter on its datasets and fault types."""
    groups = defaultdict(list)
    for case_id in case_ids:
        groups[group_of(case_id)].append(case_id)
    sides = {"development": [], "heldout": []}
    lead = Counter()  # development cases minus held-out cases per key
    for group in sorted(groups, key=lambda g: (-len(groups[g]), _hash(g))):
        members = groups[group]
        keys = Counter()
        for case_id in members:
            name = case_id.split("/")[0]
            # fault types count double, otherwise a small dataset can put one type on a single side
            keys.update({name: 1, (name, group[2]): 2})
        tilt = sum(lead[k] * n for k, n in keys.items())
        to_development = tilt < 0 or (tilt == 0 and int(_hash(group), 16) % 2 == 0)
        sides["development" if to_development else "heldout"] += members
        for key, n in keys.items():
            lead[key] += n if to_development else -n
    return {side: sorted(ids) for side, ids in sides.items()}


def ci_subset(development: list[str]) -> list[str]:
    """Hash order again, taking different fault types within a dataset."""
    chosen = []
    for name in CI_DATASETS:
        by_fault = {}
        for case_id in sorted((c for c in development if c.startswith(name)), key=_hash):
            by_fault.setdefault(group_of(case_id)[2], case_id)
        chosen += list(by_fault.values())[:CI_PER_DATASET]
    return sorted(chosen)


def load() -> dict[str, list[str]]:
    return json.loads(SPLITS.read_text())


def side_of(case_id: str) -> str:
    splits = load()
    return next(side for side in ("development", "heldout") if case_id in splits[side])


if __name__ == "__main__":
    ids = [i for name in dataset.MANIFEST for i in dataset.case_ids(dataset.open_remote(name))]
    result = assign(ids)
    result["ci"] = ci_subset(result["development"])
    SPLITS.write_text(json.dumps(result, indent=1) + "\n")
    for side, members in result.items():
        print(side, len(members), dict(sorted(Counter(c.split("/")[0] for c in members).items())))
