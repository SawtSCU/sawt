"""A fixed train / test split, saved to a file so the test takes stay untouched across runs.

The test takes are never used for cross-validation, model selection or training; only the `test`
command reads them, once you have settled on a model.
"""
from __future__ import annotations

import json
import os
from datetime import datetime, timezone

import numpy as np

from .data import Take

DEFAULT_SPLIT = os.path.join("splits", "split.json")  # relative to the working directory


def make_split(takes: list[Take], n_test: int = 5, mode: str = "last", seed: int = 0) -> dict:
    """Pick `n_test` takes per (participant, class) for the test set.

    mode="last":   the most recently recorded takes. The harder, more honest choice: the test takes
                   come after everything the model trained on, as a new recording would.
    mode="random": random takes, spread across the session.
    """
    rng = np.random.default_rng(seed)
    groups: dict[tuple, list[Take]] = {}
    for t in takes:
        groups.setdefault((t.participant, t.label), []).append(t)
    test = []
    for key, ts in sorted(groups.items()):
        ts = sorted(ts, key=lambda t: t.session_start_utc)
        if len(ts) <= n_test:
            raise ValueError(f"{key}: only {len(ts)} takes, cannot hold out {n_test}")
        pick = ts[-n_test:] if mode == "last" else [ts[i] for i in rng.choice(len(ts), n_test, replace=False)]
        test += [t.take_id for t in pick]
    train = [t.take_id for t in takes if t.take_id not in set(test)]
    return dict(created_utc=datetime.now(timezone.utc).isoformat(timespec="seconds"),
                rule=f"{n_test} takes per participant and class, mode={mode}, seed={seed}",
                n_train=len(train), n_test=len(test), test=sorted(test), train=sorted(train))


def save_split(split: dict, path: str = DEFAULT_SPLIT):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(split, f, indent=2)


def load_split(path: str = DEFAULT_SPLIT) -> dict | None:
    if not path or not os.path.exists(path):
        return None
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def select(takes: list[Take], split: dict | None, subset: str) -> list[Take]:
    """subset: "train" (everything not in the test set, incl. takes recorded after the split was
    made), "test", or "all"."""
    if subset == "all" or split is None:
        if subset == "test":
            raise ValueError("no split file: run `python -m esl split` first")
        return takes
    test = set(split["test"])
    if subset == "test":
        return [t for t in takes if t.take_id in test]
    if subset == "train":
        return [t for t in takes if t.take_id not in test]
    raise ValueError(subset)
