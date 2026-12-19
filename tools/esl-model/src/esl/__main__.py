"""Command line: python -m esl {split,evaluate,train,test,predict,live-replay,inspect,export-mobile,golden} ...  (run from the pipeline folder)

Order: split (once) -> evaluate (choose a model, training takes only) -> train -> test (held-out takes)."""
from __future__ import annotations

import argparse
import glob
import json
import logging
import os
import sys
import warnings

import joblib
import numpy as np
import pandas as pd
from sklearn.metrics import confusion_matrix, f1_score

from . import __version__
from .config import Config
from .data import load_dataset, load_take_dir
from .evaluate import cross_validate, format_summary
from .models import make_model
from .preprocess import prepare
from .split import DEFAULT_SPLIT, load_split, make_split, save_split, select

DEFAULT_DATA = "sessions"  # the collector GUI's default output folder; override with --data


def _cfg(a, **over) -> Config:
    cfg = Config.from_dict(json.load(open(a.config))) if getattr(a, "config", None) else Config()
    if getattr(a, "streams", None):
        cfg.streams = tuple(a.streams)
    if getattr(a, "semg_norm", None):
        cfg.semg_norm = a.semg_norm
    for k, v in over.items():
        setattr(cfg, k, v)
    return cfg


def _load(a, cfg, subset):
    takes = load_dataset(a.data, classes=a.classes)
    split = load_split(a.split_file)
    if split is None and subset == "train":
        print(f"WARNING: no split file at {os.path.abspath(a.split_file)}; using ALL takes, none held out "
              "for testing. Run `python -m esl split` first.\n")
    takes = select(takes, split, subset)
    if split is not None:
        print(f"using the {subset} set: {len(takes)} takes ({split['rule']})\n")
    return [prepare(t, cfg) for t in takes]


def cmd_split(a):
    path = os.path.abspath(a.split_file)
    if os.path.exists(path) and not a.force:
        sys.exit(f"{path} already exists. Keeping the same test takes is the point of the file; "
                 "pass --force only if you really want a new test set.")
    takes = load_dataset(a.data, classes=a.classes)
    split = make_split(takes, a.n_test, a.mode, a.seed)
    save_split(split, path)
    print(f"split saved to {path}\n  train: {split['n_train']} takes\n  test:  {split['n_test']} takes ({split['rule']})")
    by = {}
    for tid in split["test"]:
        part, cls, d = tid.split("/")
        by.setdefault(cls, []).append(d.split("_")[0])
    for cls, ds in sorted(by.items()):
        print(f"    {cls:<12} {', '.join(sorted(ds))}")


def cmd_evaluate(a):
    os.makedirs(a.out, exist_ok=True)
    base = _cfg(a)
    prepared = _load(a, base, "train")
    results = []
    for model in a.models:
        cfg = _cfg(a, model=model)
        for scheme in a.splits:
            try:
                s, df = cross_validate(prepared, cfg, scheme)
            except ValueError as e:
                print(f"[{model} | {scheme}] skipped: {e}\n")
                continue
            print(format_summary(s) + "\n")
            df.to_csv(os.path.join(a.out, f"predictions_{model}_{scheme}.csv"), index=False)
            results.append(s)
    json.dump(dict(version=__version__, config=base.to_dict(), results=results),
              open(os.path.join(a.out, "summary.json"), "w"), indent=2)
    print("table:")
    print(f"{'model':<8}" + "".join(f"{s:>12}" for s in a.splits))
    for model in a.models:
        accs = {r["scheme"]: r["accuracy"] for r in results if r["model"] == model}
        print(f"{model:<8}" + "".join(f"{accs[s]:>12.3f}" if s in accs else f"{'-':>12}" for s in a.splits))
    print(f"\nreports written to {os.path.abspath(a.out)}")


def cmd_train(a):
    cfg = _cfg(a, model=a.model)
    prepared = _load(a, cfg, "all" if a.all_takes else "train")
    y = np.array([p.take.label for p in prepared])
    m = make_model(cfg).fit(prepared, y)
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    split = load_split(a.split_file)
    joblib.dump(dict(version=__version__, config=cfg.to_dict(), model=m,
                     trained_on=[p.take.take_id for p in prepared],
                     split_rule=None if (split is None or a.all_takes) else split["rule"]), a.out)
    print(f"trained {cfg.model} on {len(y)} takes, classes={[str(c) for c in m.classes_]} -> {os.path.abspath(a.out)}")
    imp = m.feature_importance(15)
    if imp:
        print("top features:")
        for n, v in imp:
            print(f"  {n:<28} {v:.4f}")


def cmd_test(a):
    """Score a saved model on the held-out test takes. Run this once you've chosen a model; if you
    tune things after looking at these numbers, the test set stops being a fair test."""
    bundle = joblib.load(a.model)
    cfg = Config.from_dict(bundle["config"])
    m = bundle["model"]
    prepared = _load(a, cfg, "test")
    leaked = set(bundle.get("trained_on", [])) & {p.take.take_id for p in prepared}
    if leaked:
        sys.exit(f"{len(leaked)} test takes were used to train this model (e.g. {sorted(leaked)[0]}); "
                 "retrain with `python -m esl train` so the test is fair.")
    proba = m.predict_proba(prepared)
    rows = []
    for p, pb in zip(prepared, proba):
        order = np.argsort(pb)[::-1]
        pred = m.classes_[order[0]]
        top = ", ".join(f"{m.classes_[i]} {pb[i]:.2f}" for i in order[:3])
        ok = "OK" if pred == p.take.label else f"WRONG (label {p.take.label})"
        print(f"{p.take.label:<11} take-{p.take.take:02d}: {pred:<11} ({top})  {ok}")
        rows.append(dict(take_id=p.take.take_id, true=p.take.label, pred=str(pred), confidence=round(float(pb.max()), 3)))
    df = pd.DataFrame(rows)
    labels = sorted(set(df.true) | set(df.pred))
    s = dict(scheme="held-out test", model=cfg.model, n_takes=len(df),
             accuracy=float((df.true == df.pred).mean()),
             macro_f1=float(f1_score(df.true, df.pred, average="macro")), labels=labels,
             confusion=confusion_matrix(df.true, df.pred, labels=labels).tolist(),
             trained_on_n=len(bundle.get("trained_on", [])))
    print("\n" + format_summary(s))
    os.makedirs(a.out, exist_ok=True)
    df.to_csv(os.path.join(a.out, "test_predictions.csv"), index=False)
    json.dump(s, open(os.path.join(a.out, "test_summary.json"), "w"), indent=2)
    print(f"\nwritten to {os.path.abspath(a.out)}")


def cmd_predict(a):
    bundle = joblib.load(a.model)
    cfg = Config.from_dict(bundle["config"])
    m = bundle["model"]
    seen = {os.path.basename(t) for t in bundle.get("trained_on", [])}
    dirs = [d for pat in a.take_dirs for d in (glob.glob(pat) or [pat]) if os.path.isdir(d)]
    if not dirs:
        sys.exit("no take folders found")
    n_ok = n_lab = n_seen = 0
    for d in dirs:
        name = os.path.basename(os.path.normpath(d))
        try:
            p = prepare(load_take_dir(d), cfg)
        except Exception as e:  # noqa: BLE001 - report and keep going over many folders
            print(f"{name}: ERROR {e}")
            continue
        proba = m.predict_proba([p])[0]
        order = np.argsort(proba)[::-1]
        top = ", ".join(f"{m.classes_[i]} {proba[i]:.2f}" for i in order[:3])
        true = p.take.label
        mark = ""
        if true in m.classes_:
            n_lab += 1
            n_ok += m.classes_[order[0]] == true
            mark = "  OK" if m.classes_[order[0]] == true else f"  WRONG (label {true})"
        seg = "" if p.seg_found else "  [no gesture detected, used whole take]"
        was_seen = name in seen
        n_seen += was_seen
        flag = "  [in training set]" if was_seen else "  [unseen]"
        print(f"{name}: {m.classes_[order[0]]}  ({top}){mark}{flag}{seg}")
    if n_lab:
        print(f"\n{n_ok}/{n_lab} correct where the folder's metadata had a known label")
    if n_seen:
        print(f"note: {n_seen} of these takes were used to train the model, so they are not a fair test")


def cmd_live_replay(a):
    """Stream recorded take folders through the live recogniser, as if they arrived over BLE."""
    from .live import GesturePrediction, GestureStarted, LiveConfig, LiveRecognizer, replay_take_dirs
    dirs = [d for pat in a.take_dirs for d in sorted(glob.glob(pat) or [pat]) if os.path.isdir(d)]
    if not dirs:
        sys.exit("no take folders found")
    rec = LiveRecognizer.from_bundle(a.model, LiveConfig(end_quiet_s=a.end_quiet))
    truth, events = replay_take_dirs(rec, dirs, pause_s=a.pause)
    t0 = truth[0][2]
    marks = sorted([(s - t0, f"{os.path.basename(os.path.normpath(d))[:7]} ({lab}) starts") for lab, d, s, _ in truth] +
                   [((e.t_start if isinstance(e, GestureStarted) else e.t_end + e.latency_s) - t0,
                     "  gesture started..." if isinstance(e, GestureStarted) else
                     f"  -> {e.label} {e.confidence:.2f}{' (uncertain)' if e.uncertain else ''}"
                     f"  [gesture {e.t_start - t0:.1f}-{e.t_end - t0:.1f}s]")
                    for e in events])
    for t, msg in marks:
        print(f"{t:7.1f}s {msg}")
    preds = [e for e in events if isinstance(e, GesturePrediction)]
    ok = sum(1 for lab, _, s, e in truth
             if len(m := [p for p in preds if s - 0.5 <= (p.t_start + p.t_end) / 2 <= e]) == 1 and m[0].label == lab)
    print(f"\n{ok}/{len(truth)} takes: exactly one gesture detected and labelled as in its metadata")


def cmd_inspect(a):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    cfg = _cfg(a)
    prepared = [prepare(t, cfg) for t in load_dataset(a.data, classes=a.classes)]
    n = len(prepared)
    cols = 10
    rows = int(np.ceil(n / cols))
    fig, ax = plt.subplots(rows, cols, figsize=(3 * cols, 2.2 * rows), squeeze=False)
    for axi, p in zip(ax.flat, prepared):
        e = p.emg_env.sum(1)
        g = np.linalg.norm(p.xiao[:, 3:], axis=1)
        axi.plot(p.t, e / e.max(), lw=0.6, label="sEMG")
        axi.plot(p.t, g / max(g.max(), 1), lw=0.6, label="gyro")
        axi.axvspan(p.t[p.seg[0]], p.t[p.seg[1] - 1], alpha=0.2, color="g" if p.seg_found else "r")
        axi.set_title(f"{p.take.label} {p.take.take}", fontsize=8)
        axi.tick_params(labelsize=6)
    for axi in ax.flat[n:]:
        axi.axis("off")
    ax.flat[0].legend(fontsize=6)
    plt.tight_layout()
    plt.savefig(a.out, dpi=60)
    print(f"segmentation plot ({n} takes, green = detected gesture, red = fallback) -> {os.path.abspath(a.out)}")


def cmd_export_mobile(a):
    from .live import load_bundle
    from .mobile import export_mobile, model_version

    model, cfg, _ = load_bundle(a.model)
    data = export_mobile(model, cfg, model_version(a.model, cfg))
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(data, f, separators=(",", ":"))
    print(f"exported {data['modelVersion']} ({len(data['featureNames'])} features, classes={data['classes']}) -> {a.out}")


def cmd_golden(a):
    from .mobile import write_golden

    for path in write_golden(a.out):
        print(f"wrote {path}")


def main(argv=None):
    ap = argparse.ArgumentParser(prog="esl", description=__doc__)
    ap.add_argument("-v", "--verbose", action="store_true")
    sub = ap.add_subparsers(dest="cmd", required=True)

    def common(p, data=True, cfg=True):
        if data:
            p.add_argument("--data", default=DEFAULT_DATA, help="folder with index.csv (default: %(default)s)")
            p.add_argument("--classes", nargs="+", help="only these sentence_ids")
            p.add_argument("--split-file", default=DEFAULT_SPLIT, help="train/test split (default: %(default)s)")
        if cfg:
            p.add_argument("--config", help="JSON file overriding Config fields")
            p.add_argument("--streams", nargs="+", choices=["semg", "xiao", "armband"])
            p.add_argument("--semg-norm", choices=["rest", "none"])

    p = sub.add_parser("split", help="hold out a fixed set of test takes (do this once, first)")
    common(p, cfg=False)
    p.add_argument("--n-test", type=int, default=5, help="test takes per participant and class (default 5)")
    p.add_argument("--mode", choices=["last", "random"], default="last",
                   help="last = most recently recorded takes (default), random = spread over the session")
    p.add_argument("--seed", type=int, default=0)
    p.add_argument("--force", action="store_true", help="overwrite an existing split file")
    p.set_defaults(fn=cmd_split)

    p = sub.add_parser("evaluate", help="cross-validate models on the training takes")
    common(p)
    p.add_argument("--models", nargs="+", default=["rf", "logreg", "svm", "cnn"], choices=["rf", "logreg", "svm", "cnn"])
    p.add_argument("--splits", nargs="+", default=["kfold", "chrono", "participant"], choices=["kfold", "chrono", "participant"])
    p.add_argument("--out", default="reports")
    p.set_defaults(fn=cmd_evaluate)

    p = sub.add_parser("train", help="train on the training takes and save a model bundle")
    common(p)
    p.add_argument("--model", default="logreg", choices=["rf", "logreg", "svm", "cnn"])
    p.add_argument("--out", default="models/esl_model.joblib")
    p.add_argument("--all-takes", action="store_true",
                   help="also train on the test takes (only for a final model after testing is done)")
    p.set_defaults(fn=cmd_train)

    p = sub.add_parser("test", help="score a saved model on the held-out test takes")
    common(p, cfg=False)
    p.add_argument("--model", default="models/esl_model.joblib")
    p.add_argument("--out", default="reports")
    p.set_defaults(fn=cmd_test)

    p = sub.add_parser("predict", help="classify take folders with a saved model")
    p.add_argument("--model", default="models/esl_model.joblib")
    p.add_argument("take_dirs", nargs="+", help="take folders (globs allowed)")
    p.set_defaults(fn=cmd_predict)

    p = sub.add_parser("live-replay", help="stream take folders through the live recogniser (no hardware needed)")
    p.add_argument("--model", default="models/esl_model.joblib")
    p.add_argument("--pause", type=float, default=2.5, help="seconds of rest inserted between takes")
    p.add_argument("--end-quiet", type=float, default=2.2, help="seconds without activity that end a gesture")
    p.add_argument("take_dirs", nargs="+", help="take folders, played in this order (globs allowed)")
    p.set_defaults(fn=cmd_live_replay)

    p = sub.add_parser("inspect", help="plot activity segmentation of every take")
    common(p)
    p.add_argument("--out", default="reports/segmentation.png")
    p.set_defaults(fn=cmd_inspect)

    p = sub.add_parser("export-mobile", help="export a logreg bundle as JSON for the Android app")
    p.add_argument("--model", default="models/esl_model.joblib")
    p.add_argument("--out", default="models/esl_model.mobile.json")
    p.set_defaults(fn=cmd_export_mobile)

    p = sub.add_parser("golden", help="write esl-prep-v1 golden vectors for the Android port")
    p.add_argument("--out", default="../../contracts/golden/esl-prep-v1")
    p.set_defaults(fn=cmd_golden)

    a = ap.parse_args(argv)
    logging.basicConfig(level=logging.INFO if a.verbose else logging.WARNING, format="%(levelname)s %(message)s")
    warnings.filterwarnings("ignore", category=UserWarning)
    if a.cmd == "inspect":
        os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    a.fn(a)


if __name__ == "__main__":
    main()
