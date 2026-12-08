"""Cross-validation schemes.

kfold        stratified 5-fold over takes. Optimistic: neighbouring takes of the same block end up
             in both train and test.
chrono       per participant and class, train on the earlier half of the takes and test on the later
             half, then the other way round. Shows whether the model survives drift within a session
             (electrode shift, fatigue, sweat).
participant  leave-one-participant-out. The number that matters for a real product; needs >= 2
             participants.
"""
from __future__ import annotations

import numpy as np
import pandas as pd
from sklearn.metrics import confusion_matrix, f1_score
from sklearn.model_selection import StratifiedKFold

from .config import Config
from .models import make_model
from .preprocess import Prepared


def split_indices(prepared: list[Prepared], scheme: str, seed: int = 0):
    y = np.array([p.take.label for p in prepared])
    if scheme == "kfold":
        n = min(5, np.bincount(np.unique(y, return_inverse=True)[1]).min())
        yield from StratifiedKFold(n, shuffle=True, random_state=seed).split(np.zeros(len(y)), y)
    elif scheme == "chrono":
        early = np.zeros(len(prepared), bool)
        groups = {}
        for i, p in enumerate(prepared):
            groups.setdefault((p.take.participant, p.take.label), []).append(i)
        for ids in groups.values():
            ids = sorted(ids, key=lambda i: prepared[i].take.session_start_utc)
            early[ids[: len(ids) // 2]] = True
        idx = np.arange(len(prepared))
        yield idx[early], idx[~early]
        yield idx[~early], idx[early]
    elif scheme == "participant":
        parts = np.array([p.take.participant for p in prepared])
        if len(set(parts)) < 2:
            raise ValueError("needs at least 2 participants (only %s recorded)" % ", ".join(sorted(map(str, set(parts)))))
        for q in sorted(set(parts)):
            yield np.flatnonzero(parts != q), np.flatnonzero(parts == q)
    else:
        raise ValueError(f"unknown scheme {scheme!r}")


def cross_validate(prepared: list[Prepared], cfg: Config, scheme: str):
    y = np.array([p.take.label for p in prepared])
    rows = []
    for fold, (tr, te) in enumerate(split_indices(prepared, scheme, cfg.seed)):
        m = make_model(cfg).fit([prepared[i] for i in tr], y[tr])
        proba = m.predict_proba([prepared[i] for i in te])
        pred = m.classes_[proba.argmax(1)]
        for i, pr, pb in zip(te, pred, proba.max(1)):
            p = prepared[i]
            rows.append(dict(fold=fold, take_id=p.take.take_id, participant=p.take.participant,
                             take=p.take.take, true=y[i], pred=pr, confidence=round(float(pb), 3)))
    df = pd.DataFrame(rows)
    labels = sorted(set(y))
    summary = dict(
        scheme=scheme, model=cfg.model, n_takes=len(df),
        accuracy=float((df.true == df.pred).mean()),
        macro_f1=float(f1_score(df.true, df.pred, average="macro")),
        labels=labels,
        confusion=confusion_matrix(df.true, df.pred, labels=labels).tolist(),
    )
    return summary, df


def format_summary(s) -> str:
    lines = [f"[{s['model']} | {s['scheme']}] takes={s['n_takes']}  accuracy={s['accuracy']:.3f}  macro-F1={s['macro_f1']:.3f}"]
    w = max(len(l) for l in s["labels"])
    lines.append(" " * (w + 2) + "  ".join(f"{l[:6]:>6}" for l in s["labels"]) + "   <- predicted")
    for l, row in zip(s["labels"], s["confusion"]):
        lines.append(f"{l:>{w}}  " + "  ".join(f"{v:>6}" for v in row))
    return "\n".join(lines)
