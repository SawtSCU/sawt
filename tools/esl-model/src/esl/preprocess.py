"""Filtering, resampling to a common grid, and activity segmentation."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd
from scipy.interpolate import PchipInterpolator
from scipy.ndimage import median_filter
from scipy.signal import butter, iirnotch, sosfiltfilt, filtfilt

from .config import Config
from .data import SEMG_FS, Take


@dataclass
class Prepared:
    """A take after preprocessing. All `*_g` arrays live on the common grid `t`."""
    take: Take
    t: np.ndarray            # (T,) grid times, s
    emg_env: np.ndarray      # (T, 8) sEMG moving-RMS envelope (rest-normalised if configured)
    xiao: np.ndarray         # (T, 6) XIAO accel g + gyro dps
    armband: np.ndarray      # (T, 9) armband IMU/orientation, raw counts centred on 0
    semg_f: np.ndarray       # (N, 8) band-passed raw sEMG at 500 Hz (rest-normalised if configured)
    semg_t: np.ndarray       # (N,)
    active: np.ndarray       # (T,) bool activity mask
    seg: tuple[int, int]     # [start, stop) grid indices of the trimmed gesture
    seg_found: bool          # False when segmentation fell back to the whole take

    def segment(self):
        a, b = self.seg
        s0, s1 = np.searchsorted(self.semg_t, [self.t[a], self.t[b - 1]])
        return dict(emg_env=self.emg_env[a:b], xiao=self.xiao[a:b], armband=self.armband[a:b],
                    semg_f=self.semg_f[s0:s1], t=self.t[a:b])


def filter_semg(x: np.ndarray, cfg: Config) -> np.ndarray:
    sos = butter(4, cfg.semg_band, btype="band", fs=SEMG_FS, output="sos")
    y = sosfiltfilt(sos, x - x.mean(0), axis=0)
    for f0 in (cfg.mains_hz, 2 * cfg.mains_hz):
        if cfg.mains_hz and f0 < SEMG_FS / 2:
            b, a = iirnotch(f0, 30, fs=SEMG_FS)
            y = filtfilt(b, a, y, axis=0)
    return y


def moving_rms(x: np.ndarray, win: int) -> np.ndarray:
    k = np.ones(win) / win
    p = np.apply_along_axis(lambda c: np.convolve(c, k, mode="same"), 0, x ** 2)
    return np.sqrt(np.maximum(p, 0))


def _interp(t_src, y_src, t_dst):
    """Shape-preserving interpolation; holds the edge values outside the recorded span."""
    keep = np.r_[True, np.diff(t_src) > 0]
    t_src, y_src = t_src[keep], y_src[keep]
    out = PchipInterpolator(t_src, y_src, axis=0, extrapolate=False)(t_dst)
    lo, hi = t_dst < t_src[0], t_dst > t_src[-1]
    out[lo] = y_src[0]
    out[hi] = y_src[-1]
    return out


def quiet_window(env: np.ndarray, n: int) -> slice:
    """The quietest stretch of `n` frames (lowest summed sEMG envelope), taken as rest.

    A percentile of the whole take fails when the person is already contracting for most of it
    (e.g. a fist squeezed before recording starts); the quietest short window does not, as long as
    the take contains about half a second of rest anywhere.
    """
    s = env.sum(1) if env.ndim == 2 else env
    n = max(1, min(n, len(s)))
    mov = np.convolve(s, np.ones(n) / n, mode="valid")
    i = int(np.argmin(mov))
    return slice(i, i + n)


def _quiet_level(env_sum: np.ndarray, n: int) -> float:
    return float(env_sum[quiet_window(env_sum, n)].mean()) + 1e-9


def prepare(take: Take, cfg: Config) -> Prepared:
    semg_f = filter_semg(take.semg, cfg)
    env500 = moving_rms(semg_f, max(1, int(cfg.envelope_win_s * SEMG_FS)))

    t_end = min(take.semg_t[-1], take.imu_t[-1])
    t_start = max(take.semg_t[0], take.imu_t[0])
    t = np.arange(t_start, t_end, 1 / cfg.grid_fs)
    emg_env = _interp(take.semg_t, env500, t)
    xiao = _interp(take.imu_t, take.imu, t)
    armband = _interp(take.armband_imu_t, take.armband_imu, t)

    if cfg.semg_norm == "rest":
        rest = emg_env[quiet_window(emg_env, int(cfg.rest_win_s * cfg.grid_fs))].mean(0) + 1e-6  # per channel
        emg_env = emg_env / rest
        semg_f = semg_f / rest
    elif cfg.semg_norm != "none":
        raise ValueError(f"unknown semg_norm {cfg.semg_norm!r}")

    active, seg, found = segment_activity(t, emg_env, xiao, cfg)
    return Prepared(take, t, emg_env, xiao, armband, semg_f, take.semg_t, active, seg, found)


def activity_mask(emg_env, xiao, cfg: Config, quiet_level) -> np.ndarray:
    """Frames where the summed sEMG envelope exceeds `seg_emg_ratio` x `quiet_level` (a scalar,
    or one value per frame) or the XIAO gyro magnitude exceeds `seg_gyro_dps`; median-smoothed."""
    env_sum = emg_env.sum(1)
    emg_act = env_sum / quiet_level > cfg.seg_emg_ratio
    gyro_act = np.linalg.norm(xiao[:, 3:6], axis=1) > cfg.seg_gyro_dps
    k = max(1, int(cfg.seg_smooth_s * cfg.grid_fs)) | 1
    return median_filter((emg_act | gyro_act).astype(np.uint8), size=k).astype(bool)


def rolling_quiet_level(emg_env, cfg: Config, lookback_s: float) -> np.ndarray:
    """Per-frame rest level for streams: the quietest `rest_win_s` window (lowest mean summed
    envelope) within the preceding `lookback_s`. Follows slow baseline drift (electrode contact,
    sweat) that a single take-wide quiet level cannot."""
    env_sum = emg_env.sum(1)
    n = max(1, int(cfg.rest_win_s * cfg.grid_fs))
    mov = np.convolve(env_sum, np.ones(n) / n, mode="full")[: len(env_sum)]  # trailing mean
    mov[: n - 1] = np.inf  # incomplete windows
    w = max(1, int(lookback_s * cfg.grid_fs))
    out = np.array(pd.Series(mov).rolling(w, min_periods=1).min())
    first = out[np.isfinite(out)]
    out[~np.isfinite(out)] = first[0] if len(first) else 1.0  # before the first full window
    return out + 1e-9


def segment_activity(t, emg_env, xiao, cfg: Config):
    active = activity_mask(emg_env, xiao, cfg, _quiet_level(emg_env.sum(1), int(cfg.rest_win_s * cfg.grid_fs)))
    idx = np.flatnonzero(active)
    n = len(t)
    if len(idx) == 0 or (idx[-1] - idx[0]) / cfg.grid_fs < cfg.seg_min_s:
        return active, (0, n), False
    pad = int(cfg.seg_pad_s * cfg.grid_fs)
    return active, (max(0, idx[0] - pad), min(n, idx[-1] + 1 + pad)), True
