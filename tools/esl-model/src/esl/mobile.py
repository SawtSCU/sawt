"""On-device model export and golden vectors for the Android port of the pipeline.

- `export_mobile`: a logistic-regression bundle -> plain JSON (`sawt-esl-mobile-v1`) that the app
  evaluates with the same feature code, ported to Kotlin.
- `golden_vector`: raw BLE-style packets -> expected `esl-prep-v1` payload, segment, features and
  probabilities. The Android unit tests replay these to prove the Kotlin port matches Python.
"""
from __future__ import annotations

import hashlib
from pathlib import Path

import numpy as np
from scipy.signal import butter, iirnotch

from .config import Config
from .data import SEMG_FS, take_from_streams
from .features import extract_features
from .preprocess import prepare
from .wire import FEATURE_VERSION, payload_from_prepared, prepared_from_payload

MOBILE_FORMAT = "sawt-esl-mobile-v1"
FRAME_SAMPLES = 10  # BT-11: 10 sEMG samples per 20 ms frame


def model_version(bundle_path: str | Path, cfg: Config) -> str:
    digest = hashlib.sha256(Path(bundle_path).read_bytes()).hexdigest()[:8]
    return f"esl-{cfg.model}-{digest}"


def filter_coefficients(cfg: Config) -> dict:
    """The exact filters `filter_semg` applies, so the phone can hard-code and check them."""
    sos = butter(4, cfg.semg_band, btype="band", fs=SEMG_FS, output="sos")
    notches = [iirnotch(f0, 30, fs=SEMG_FS) for f0 in (cfg.mains_hz, 2 * cfg.mains_hz)
               if cfg.mains_hz and f0 < SEMG_FS / 2]
    return {"bandpassSos": sos.tolist(),
            "notches": [{"b": b.tolist(), "a": a.tolist()} for b, a in notches]}


def export_mobile(model, cfg: Config, version: str) -> dict:
    """Plain-JSON form of a trained logistic-regression `FeatureModel`."""
    if cfg.model != "logreg":
        raise ValueError(f"only logreg can be exported for the phone, not {cfg.model!r}")
    scaler = model.clf.named_steps["standardscaler"]
    clf = model.clf.named_steps["logisticregression"]
    return {
        "format": MOBILE_FORMAT,
        "featureVersion": FEATURE_VERSION,
        "modelVersion": version,
        "classes": [str(c) for c in model.classes_],
        "featureNames": list(model.feature_names),
        "scalerMean": scaler.mean_.tolist(),
        "scalerScale": scaler.scale_.tolist(),
        # One row for two classes (probability of classes[1] = expit), else one row per class (softmax).
        "coef": clf.coef_.tolist(),
        "intercept": clf.intercept_.tolist(),
        "config": {k: getattr(cfg, k) for k in (
            "grid_fs", "streams", "seq_len", "shape_points", "rest_win_s", "seg_emg_ratio", "seg_gyro_dps",
            "seg_smooth_s", "seg_pad_s", "seg_min_s")},
    }


def synthetic_packets(sign: str, seed: int, seconds: float = 4.0) -> dict:
    """BLE packets for a 1 s rest / 2 s sign / 1 s rest window: "FIST" = muscle, "WAVE" = motion.

    Device and host clocks jitter like the real collector's, so clock alignment is exercised too.
    """
    rng = np.random.default_rng(seed)
    n_frames = int(seconds / 0.02)
    host0, dev0 = 1000.0 + rng.uniform(0, 1), 5000 + int(rng.integers(0, 1000))
    frames = []
    for f in range(n_frames):
        ts = (f * FRAME_SAMPLES + np.arange(FRAME_SAMPLES)) / SEMG_FS
        active = (ts > 1) & (ts < 3)
        amp = np.where(active, 25.0 if sign == "FIST" else 3.0, 1.0)
        emg = 127 + rng.normal(0, 1, (FRAME_SAMPLES, 8)) * amp[:, None] * np.linspace(1, 2, 8)
        frames.append({
            "hostS": round(host0 + f * 0.02 + 0.03 + abs(rng.normal(0, 0.004)), 6),
            "deviceMs": dev0 + f * 20,
            "samples": np.clip(np.round(emg), 0, 255).astype(int).tolist(),
            "armband": (127 + rng.integers(-2, 3, 9)).tolist(),
        })
    imu = []
    for k, t in enumerate(np.arange(0, seconds, 0.1)):
        gyro = rng.normal(0, 1, 3)
        if sign == "WAVE" and 1 < t < 3:
            gyro[2] += 120 * np.sin(2 * np.pi * t)
        acc = np.array([0.37, -0.47, 0.85]) + rng.normal(0, 0.01, 3)
        imu.append({"hostS": round(host0 + t + 0.01 * k / 40, 6), "values": np.r_[acc, gyro].tolist()})
    return {"semgFrames": frames, "imu": imu}


def take_from_packets(packets: dict):
    frames, imu = packets["semgFrames"], packets["imu"]
    n = [len(f["samples"]) for f in frames]
    return take_from_streams(
        semg_dev_ms=np.repeat([f["deviceMs"] for f in frames], n),
        semg_host_s=np.repeat([f["hostS"] for f in frames], n),
        semg_counts=np.vstack([f["samples"] for f in frames]),
        armband_counts=np.repeat([f["armband"] for f in frames], n, axis=0),
        imu_host_s=np.array([p["hostS"] for p in imu]),
        imu_values=np.array([p["values"] for p in imu]),
    )


def golden_vector(packets: dict, cfg: Config, model=None) -> dict:
    """Expected outputs of every pipeline stage for one window of raw packets."""
    semg, grid = payload_from_prepared(prepare(take_from_packets(packets), cfg))
    p = prepared_from_payload(semg, grid, cfg)
    feats = extract_features(p, cfg)
    out = {
        "featureVersion": FEATURE_VERSION,
        "input": packets,
        "expected": {
            "semg": semg.tolist(),
            "grid": grid.tolist(),
            "segment": [int(p.seg[0]), int(p.seg[1])],
            "segmentFound": bool(p.seg_found),
            "features": {k: float(v) for k, v in feats.items()},
        },
    }
    if model is not None:
        proba = model.predict_proba([p])[0]
        out["expected"]["probabilities"] = {str(c): float(v) for c, v in zip(model.classes_, proba)}
    return out


def write_golden(out_dir: str | Path, n_train: int = 8) -> list[Path]:
    """Write filters.json, demo-model.json (a logreg trained on synthetic windows: tests and demo
    only, never a production model) and one golden vector per synthetic sign."""
    import json

    from .models import make_model

    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    cfg = Config(model="logreg")
    signs = ["FIST", "WAVE"]

    def prepared(sign, seed):
        semg, grid = payload_from_prepared(prepare(take_from_packets(synthetic_packets(sign, seed)), cfg))
        return prepared_from_payload(semg, grid, cfg)

    train = [(s, prepared(s, 100 + i)) for i in range(n_train) for s in signs]
    model = make_model(cfg).fit([p for _, p in train], np.array([s for s, _ in train]))

    def dump(name, obj):
        path = out / name
        path.write_text(json.dumps(obj, separators=(",", ":")), encoding="utf-8")
        return path

    written = [dump("filters.json", {"featureVersion": FEATURE_VERSION, **filter_coefficients(cfg)}),
               dump("demo-model.json", export_mobile(model, cfg, "esl-logreg-synthetic-demo"))]
    for i, sign in enumerate(signs):
        written.append(dump(f"{sign.lower()}.json", golden_vector(synthetic_packets(sign, seed=i + 1), cfg, model)))
    return written
