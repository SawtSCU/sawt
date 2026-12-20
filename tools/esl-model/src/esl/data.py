"""Loading, validation and clock alignment of recorded takes.

A take folder holds:
  <CLASS>_<P>_take-NN_imu.csv   XIAO MG24 6-axis IMU, host receive times only (~10 Hz today)
  <CLASS>_<P>_take-NN_semg.csv  SEMG PRO / BT-11 armband: 8 sEMG ch (uint8, 500 Hz, 10 samples per
                                20 ms frame) + the armband's own IMU/orientation (uint8)
  metadata.json

Everything is put on the host monotonic clock, in seconds, relative to the take start.
"""
from __future__ import annotations

import json
import logging
import os
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

log = logging.getLogger(__name__)

SEMG_CH = [f"ch{i}" for i in range(1, 9)]
ARMBAND_IMU = ["accel_x", "accel_y", "accel_z", "gyro_x", "gyro_y", "gyro_z", "pitch", "roll", "yaw"]
XIAO_IMU = ["accel_x_g", "accel_y_g", "accel_z_g", "gyro_x_dps", "gyro_y_dps", "gyro_z_dps"]
SEMG_FS = 500.0          # Hz, from the BT-11 protocol (10 samples / 20 ms frame)
SEMG_OFFSET = 127.5      # uint8 offset-binary midpoint
EXCLUDED_STATUS = ("discarded", "rejected", "invalid")  # quality_status values the collector uses for bad takes


@dataclass
class Take:
    take_id: str                 # "<participant>/<class>/<take dir>"
    label: str                   # sentence_id, e.g. "FIST"
    participant: str
    take: int
    session_start_utc: pd.Timestamp
    quality_status: str
    semg_t: np.ndarray           # (N,) seconds, host clock, relative to t0
    semg: np.ndarray             # (N, 8) float, centred on 0, raw counts
    armband_imu_t: np.ndarray    # (F,) one row per 20 ms frame
    armband_imu: np.ndarray      # (F, 9) float, centred on 0, raw counts
    imu_t: np.ndarray            # (M,) seconds
    imu: np.ndarray              # (M, 6) accel g, gyro dps
    meta: dict = field(default_factory=dict, repr=False)

    @property
    def duration(self) -> float:
        ends = [a[-1] for a in (self.semg_t, self.imu_t) if len(a)]
        return float(max(ends)) if ends else 0.0


class TakeError(ValueError):
    pass


def _semg_sample_times(s: pd.DataFrame) -> np.ndarray:
    return semg_sample_times(s["device_timestamp_ms"].to_numpy(np.int64),
                             s["host_receive_monotonic_ns"].to_numpy(np.int64) / 1e9)


def semg_sample_times(dev_ms: np.ndarray, host_s: np.ndarray) -> np.ndarray:
    """Per-sample host times (s) for the sEMG stream, one row per sample.

    The armband stamps each 10-sample frame with its own millisecond clock; the host stamps the BLE
    notification. Map device -> host with the smallest observed (host - device) gap, which is the
    least-delayed packet and so the best estimate of the clock offset; then spread the samples
    of a frame evenly over the frame period.
    """
    dev_ms = np.asarray(dev_ms, np.int64)
    host_s = np.asarray(host_s, float)
    frame_start = np.r_[True, dev_ms[1:] != dev_ms[:-1]]
    frame_idx = np.cumsum(frame_start) - 1
    pos_in_frame = np.arange(len(dev_ms)) - np.flatnonzero(frame_start)[frame_idx]
    offset = np.min(host_s[frame_start] - dev_ms[frame_start] / 1e3)
    # the device timestamp marks the end of acquisition of the frame's last sample
    n_in_frame = np.bincount(frame_idx)[frame_idx]
    t = dev_ms / 1e3 + offset - (n_in_frame - 1 - pos_in_frame) / SEMG_FS
    return t


def load_take(root: str, row: pd.Series) -> Take:
    d = os.path.join(root, row["session_dir"])
    imu_p = os.path.join(d, row["data_file"])
    semg_p = os.path.join(d, row["semg_file"])
    for p in (imu_p, semg_p):
        if not os.path.exists(p):
            raise TakeError(f"missing file {p}")
    imu = pd.read_csv(imu_p)
    s = pd.read_csv(semg_p)
    if len(s) < SEMG_FS:  # < 1 s of sEMG
        raise TakeError(f"too little sEMG ({len(s)} samples)")
    if len(imu) < 5:
        raise TakeError(f"too little IMU ({len(imu)} packets)")

    if "host_time_est_ns" in s.columns and s["host_time_est_ns"].notna().all():
        semg_t = s["host_time_est_ns"].to_numpy(np.int64) / 1e9
    else:
        semg_t = _semg_sample_times(s)
    if "host_time_est_ns" in imu.columns and imu["host_time_est_ns"].notna().all():
        imu_t = imu["host_time_est_ns"].to_numpy(np.int64) / 1e9
    else:
        imu_t = imu["host_receive_monotonic_ns"].to_numpy(np.int64) / 1e9
    t0 = min(semg_t[0], imu_t[0])

    frame_start = np.r_[True, s["device_timestamp_ms"].to_numpy()[1:] != s["device_timestamp_ms"].to_numpy()[:-1]]
    meta_p = os.path.join(d, "metadata.json")
    meta = json.load(open(meta_p, encoding="utf-8")) if os.path.exists(meta_p) else {}

    return Take(
        take_id=row["session_dir"],
        label=row["sentence_id"],
        participant=str(row["participant_code"]),
        take=int(row["take"]),
        session_start_utc=pd.Timestamp(row["session_start_utc"]),
        quality_status=str(row["quality_status"]),
        semg_t=semg_t - t0,
        semg=s[SEMG_CH].to_numpy(float) - SEMG_OFFSET,
        armband_imu_t=semg_t[frame_start] - t0,
        armband_imu=s.loc[frame_start, ARMBAND_IMU].to_numpy(float) - SEMG_OFFSET,
        imu_t=imu_t - t0,
        imu=imu[XIAO_IMU].to_numpy(float),
        meta=meta,
    )


def take_from_streams(
    *,
    semg_dev_ms: np.ndarray,
    semg_host_s: np.ndarray,
    semg_counts: np.ndarray,
    armband_counts: np.ndarray,
    imu_host_s: np.ndarray,
    imu_values: np.ndarray,
    label: str = "?",
    take_id: str = "live",
) -> Take:
    """Build a Take from raw stream arrays, exactly as `load_take` would from the CSV files.

    semg_dev_ms / semg_host_s / semg_counts: one row per sEMG sample (frame values repeated);
    semg_counts are the raw uint8 channel values. armband_counts: (N, 9) raw uint8 armband
    accel/gyro/pitch/roll/yaw per sample row. imu_values: (M, 6) XIAO accel g + gyro dps.
    Used by live inference so streamed data goes through the same code path as training data.
    """
    semg_dev_ms = np.asarray(semg_dev_ms, np.int64)
    if len(semg_dev_ms) < SEMG_FS or len(imu_host_s) < 5:
        raise TakeError("not enough data")
    semg_t = semg_sample_times(semg_dev_ms, semg_host_s)
    imu_t = np.asarray(imu_host_s, float)
    t0 = min(semg_t[0], imu_t[0])
    frame_start = np.r_[True, semg_dev_ms[1:] != semg_dev_ms[:-1]]
    return Take(
        take_id=take_id, label=label, participant="?", take=0,
        session_start_utc=pd.Timestamp.now(tz="UTC"), quality_status="live",
        semg_t=semg_t - t0,
        semg=np.asarray(semg_counts, float) - SEMG_OFFSET,
        armband_imu_t=semg_t[frame_start] - t0,
        armband_imu=np.asarray(armband_counts, float)[frame_start] - SEMG_OFFSET,
        imu_t=imu_t - t0,
        imu=np.asarray(imu_values, float),
    )


def load_take_dir(take_dir: str) -> Take:
    """Load one take folder on its own (no index.csv needed), e.g. a new recording to classify."""
    take_dir = os.path.abspath(take_dir)
    meta_p = os.path.join(take_dir, "metadata.json")
    meta = json.load(open(meta_p, encoding="utf-8")) if os.path.exists(meta_p) else {}
    files = os.listdir(take_dir)
    imu_f = meta.get("data_file") or next((f for f in files if f.endswith("_imu.csv")), None)
    semg_f = meta.get("semg_file") or next((f for f in files if f.endswith("_semg.csv")), None)
    if not imu_f or not semg_f:
        raise TakeError(f"{take_dir}: needs *_imu.csv and *_semg.csv")
    lab = meta.get("signing_label") or {}
    row = pd.Series(dict(
        session_dir=os.path.basename(take_dir), data_file=imu_f, semg_file=semg_f,
        sentence_id=lab.get("sentence_id", "?"), participant_code=lab.get("participant_code", "?"),
        take=lab.get("take") or 0, quality_status=meta.get("quality_status", "?"),
        session_start_utc=meta.get("session_start_utc", "1970-01-01T00:00:00Z"),
    ))
    return load_take(os.path.dirname(take_dir), row)


def load_index(root: str, exclude_status=EXCLUDED_STATUS) -> pd.DataFrame:
    idx = pd.read_csv(os.path.join(root, "index.csv"))
    n0 = len(idx)
    idx = idx[~idx["quality_status"].isin(exclude_status)]
    idx = idx[idx["simulated"].astype(str).str.lower() != "true"]
    idx = idx[(idx["packets_received"] > 0) & (idx["semg_packets_received"] > 0)]
    if len(idx) < n0:
        log.info("index: dropped %d of %d rows (empty / simulated / rejected)", n0 - len(idx), n0)
    return idx.reset_index(drop=True)


def load_dataset(root: str, classes: list[str] | None = None, exclude_status=EXCLUDED_STATUS) -> list[Take]:
    idx = load_index(root, exclude_status)
    if classes:
        idx = idx[idx["sentence_id"].isin(classes)]
    takes = []
    for _, row in idx.iterrows():
        try:
            takes.append(load_take(root, row))
        except TakeError as e:
            log.warning("skip %s: %s", row["session_dir"], e)
    # a retried take keeps the same take number: keep the last recording of each (participant, class, take)
    takes.sort(key=lambda t: t.session_start_utc)
    latest = {}
    for t in takes:
        latest[(t.participant, t.label, t.take)] = t
    if len(latest) < len(takes):
        log.info("dedupe: %d retried takes replaced by their later recording", len(takes) - len(latest))
    out = sorted(latest.values(), key=lambda t: t.session_start_utc)
    log.info("loaded %d takes, classes=%s, participants=%s", len(out),
             sorted({t.label for t in out}), sorted({t.participant for t in out}))
    return out
