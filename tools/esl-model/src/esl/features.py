"""Turn a prepared take into (a) a flat feature vector and (b) a fixed-length sequence.

Segment duration is deliberately NOT a feature: in the first batch the moves differ in how long the
person held them, which is a recording artefact rather than a property of the sign.
"""
from __future__ import annotations

import numpy as np

from .config import Config
from .preprocess import Prepared

XIAO_NAMES = ["ax", "ay", "az", "gx", "gy", "gz"]
ARM_NAMES = ["arm_ax", "arm_ay", "arm_az", "arm_gx", "arm_gy", "arm_gz", "pitch", "roll", "yaw"]


def _resample_to(x: np.ndarray, n: int) -> np.ndarray:
    idx = np.linspace(0, len(x) - 1, n)
    return np.stack([np.interp(idx, np.arange(len(x)), c) for c in np.atleast_2d(x.T)], 1)


def _semg_td(x: np.ndarray, prefix: str) -> dict:
    """Classic time-domain sEMG features per channel (Hudgins set + log-RMS)."""
    f = {}
    eps = 1e-6
    mav = np.abs(x).mean(0)
    rms = np.sqrt((x ** 2).mean(0))
    wl = np.abs(np.diff(x, axis=0)).mean(0)
    thr = 0.01 * (np.abs(x).max(0) + eps)
    zc = ((x[:-1] * x[1:] < 0) & (np.abs(x[:-1] - x[1:]) > thr)).mean(0)
    d = np.diff(x, axis=0)
    ssc = ((d[:-1] * d[1:] < 0) & ((np.abs(d[:-1]) > thr) | (np.abs(d[1:]) > thr))).mean(0)
    pattern = mav / (mav.sum() + eps)
    for i in range(x.shape[1]):
        c = i + 1
        f[f"{prefix}logrms_{c}"] = np.log(rms[i] + eps)
        f[f"{prefix}logwl_{c}"] = np.log(wl[i] + eps)
        f[f"{prefix}zc_{c}"] = zc[i]
        f[f"{prefix}ssc_{c}"] = ssc[i]
        f[f"{prefix}pattern_{c}"] = pattern[i]
    return f


def _stats(x: np.ndarray, names: list[str], prefix: str, shape_points: int) -> dict:
    f = {}
    shape = _resample_to(x, shape_points)
    for i, n in enumerate(names):
        c = x[:, i]
        f[f"{prefix}{n}_mean"] = c.mean()
        f[f"{prefix}{n}_std"] = c.std()
        f[f"{prefix}{n}_min"] = c.min()
        f[f"{prefix}{n}_max"] = c.max()
        f[f"{prefix}{n}_absdiff"] = np.abs(np.diff(c)).mean() if len(c) > 1 else 0.0
        for k in range(shape_points):
            f[f"{prefix}{n}_shape{k}"] = shape[k, i]
    return f


def extract_features(p: Prepared, cfg: Config) -> dict:
    s = p.segment()
    f = {}
    if "semg" in cfg.streams:
        f.update(_semg_td(s["semg_f"], "emg_"))
        # temporal profile: log envelope per channel over thirds of the gesture
        env = s["emg_env"]
        for k, part in enumerate(np.array_split(env, 3)):
            for i in range(env.shape[1]):
                f[f"emg_env_third{k}_{i + 1}"] = np.log(part[:, i].mean() + 1e-6)
    if "xiao" in cfg.streams:
        f.update(_stats(s["xiao"], XIAO_NAMES, "xiao_", cfg.shape_points))
        g = np.linalg.norm(s["xiao"][:, 3:6], axis=1)
        f["xiao_gyro_mag_mean"] = g.mean()
        f["xiao_gyro_mag_max"] = g.max()
    if "armband" in cfg.streams:
        f.update(_stats(s["armband"], ARM_NAMES, "arm_", cfg.shape_points))
    return f


def sequence(p: Prepared, cfg: Config) -> np.ndarray:
    """(channels, seq_len) array for the sequence model."""
    s = p.segment()
    parts = []
    if "semg" in cfg.streams:
        parts.append(np.log(s["emg_env"] + 1e-3))
    if "xiao" in cfg.streams:
        parts.append(s["xiao"])
    if "armband" in cfg.streams:
        parts.append(s["armband"])
    x = np.concatenate(parts, 1)
    return _resample_to(x, cfg.seq_len).T.astype(np.float32)


def build_matrix(prepared: list[Prepared], cfg: Config):
    rows = [extract_features(p, cfg) for p in prepared]
    names = list(rows[0].keys())
    X = np.array([[r[n] for n in names] for r in rows], dtype=float)
    return X, names
