"""`esl-prep-v1`: the preprocessed sentence window the phone produces (docs/backend/v3/design.md §2).

The phone runs `prepare` on the raw window and sends two streams:

- `semg` (n, 8) at 500 Hz: the filtered, rest-normalized sEMG samples whose times fall in
  [t0, t0 + m / 50), where t0 is the first grid time;
- `grid` (m, 23) at 50 Hz: sEMG envelope (8) | XIAO IMU (6) | armband IMU/orientation (9).

The receiver (the server worker or the phone's own on-device model) rebuilds a `Prepared` with
uniform time axes starting at 0 and finds the gesture segment. Both sides go through
`prepared_from_payload`, so the online and offline models see exactly the same input.
"""
from __future__ import annotations

import numpy as np
import pandas as pd

from .config import Config
from .data import Take
from .preprocess import Prepared, segment_activity

FEATURE_VERSION = "esl-prep-v1"
SEMG_HZ = 500
GRID_HZ = 50
SEMG_CHANNELS = 8
GRID_CHANNELS = 23


def payload_from_prepared(p: Prepared) -> tuple[np.ndarray, np.ndarray]:
    """(semg (n, 8), grid (m, 23)) to send for a prepared window."""
    grid = np.hstack([p.emg_env, p.xiao, p.armband])
    t0, t_end = p.t[0], p.t[0] + len(p.t) / GRID_HZ
    s0, s1 = np.searchsorted(p.semg_t, [t0, t_end])
    return p.semg_f[s0:s1], grid


def prepared_from_payload(semg: np.ndarray, grid: np.ndarray, cfg: Config) -> Prepared:
    """Rebuild a `Prepared` from received streams. No filtering or normalization happens here."""
    t = np.arange(len(grid)) / GRID_HZ
    semg_t = np.arange(len(semg)) / SEMG_HZ
    emg_env, xiao, armband = grid[:, 0:8], grid[:, 8:14], grid[:, 14:23]
    active, seg, found = segment_activity(t, emg_env, xiao, cfg)
    take = Take(
        take_id="live", label="?", participant="?", take=0,
        session_start_utc=pd.Timestamp(0, tz="UTC"), quality_status="live",
        semg_t=semg_t, semg=semg, armband_imu_t=t, armband_imu=armband, imu_t=t, imu=xiao,
    )
    return Prepared(take, t, emg_env, xiao, armband, semg, semg_t, active, seg, found)
