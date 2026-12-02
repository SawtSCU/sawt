"""Live (streaming) gesture recognition.

Feed raw packets as they arrive (`push_imu`, `push_semg_frame`) and call `step()` a few times a
second. The recogniser keeps a rolling buffer, runs the same preprocessing as training on it to
find muscle / motion activity, and when a gesture is over (no activity for `end_quiet_s`) it
classifies that stretch with the trained model.

Why wait `end_quiet_s` (default 2.2 s) after the last activity: in FLAT_RAISE the forearm is held
still at chest height for up to 2.0 s between the raise and the lowering, with almost no muscle or
rotation signal. A shorter wait would cut that sign in two. Lower it in `LiveConfig` once the
vocabulary has no long holds; it is the main latency of the live result.

Everything is driven by the packets' host monotonic timestamps, not the wall clock, so recorded
takes can be replayed through it deterministically (`replay_take_dirs`).
"""
from __future__ import annotations

import dataclasses
import os
from dataclasses import dataclass, field

import joblib
import numpy as np
import pandas as pd

from .config import Config
from .data import ARMBAND_IMU, SEMG_CH, XIAO_IMU, TakeError, take_from_streams
from .preprocess import activity_mask, prepare, rolling_quiet_level


@dataclass
class LiveConfig:
    end_quiet_s: float = 2.2      # a gesture is over after this long with no activity
    pre_s: float = 1.0            # rest kept before the gesture when classifying it
    post_s: float = 1.0           # and after it
    history_s: float = 20.0       # rolling buffer length
    baseline_s: float = 15.0      # rest level = quietest moment within this look-back
    # sEMG counts as activity above this multiple of the rest level. Higher than training's 2.0:
    # the resting signal can sit ~2.3x above an earlier quiet moment after the band shifts, while
    # a fist squeeze reaches >= 4.4x (first batch); open-hand moves are caught by the gyro.
    emg_ratio: float = 3.0
    max_gesture_s: float = 15.0   # classify anyway if activity never stops
    min_confidence: float = 0.6   # below this the prediction is flagged uncertain


@dataclass(frozen=True)
class GestureStarted:
    t_start: float                # host monotonic seconds


@dataclass(frozen=True)
class GesturePrediction:
    label: str
    confidence: float
    probabilities: dict = field(hash=False)
    t_start: float
    t_end: float
    uncertain: bool
    latency_s: float              # from the end of the gesture to this prediction

    @property
    def duration_s(self) -> float:
        return self.t_end - self.t_start


def load_bundle(path: str):
    """Load a model bundle saved by `sawt-esl train` -> (model, Config, bundle dict)."""
    bundle = joblib.load(path)
    return bundle["model"], Config.from_dict(bundle["config"]), bundle


class LiveRecognizer:
    """Not thread-safe: call push_* and step() from one thread, or guard them with a lock."""

    def __init__(self, model, cfg: Config, live: LiveConfig | None = None):
        self.model = model
        self.cfg = cfg
        self.live = live or LiveConfig()
        self._detect_cfg = dataclasses.replace(cfg, seg_emg_ratio=self.live.emg_ratio)
        self.classes = [str(c) for c in model.classes_]
        self.reset()

    @classmethod
    def from_bundle(cls, path: str, live: LiveConfig | None = None) -> "LiveRecognizer":
        model, cfg, _ = load_bundle(path)
        return cls(model, cfg, live)

    def reset(self):
        self._imu_t: list[float] = []
        self._imu_v: list[np.ndarray] = []
        self._frm_t: list[float] = []
        self._frm_dev: list[int] = []
        self._frm_emg: list[np.ndarray] = []
        self._frm_arm: list[np.ndarray] = []
        self._done_until = -np.inf     # activity that ended before this has been handled
        self._announced: float | None = None

    # ---- input -------------------------------------------------------------------------------
    def push_imu(self, host_ns: int, values) -> None:
        """XIAO packet: values = accel x,y,z (g), gyro x,y,z (deg/s)."""
        self._imu_t.append(host_ns / 1e9)
        self._imu_v.append(np.asarray(values, float))

    def push_semg_frame(self, host_ns: int, device_ms: int, samples, armband9) -> None:
        """BT-11 frame: samples = (10, 8) raw uint8 sEMG; armband9 = accel xyz, gyro xyz,
        pitch, roll, yaw as raw uint8, in the CSV column order."""
        self._frm_t.append(host_ns / 1e9)
        self._frm_dev.append(int(device_ms))
        self._frm_emg.append(np.asarray(samples, float).reshape(-1, 8))
        self._frm_arm.append(np.asarray(armband9, float))

    @property
    def now(self) -> float:
        last = [x[-1] for x in (self._imu_t, self._frm_t) if x]
        return max(last) if last else 0.0

    # ---- core --------------------------------------------------------------------------------
    def _trim(self):
        cut = self.now - self.live.history_s
        for t_list, others in ((self._imu_t, (self._imu_v,)),
                               (self._frm_t, (self._frm_dev, self._frm_emg, self._frm_arm))):
            k = int(np.searchsorted(t_list, cut))
            if k > 0:
                del t_list[:k]
                for o in others:
                    del o[:k]

    def _take(self, t_from=-np.inf, t_to=np.inf):
        """Build a Take from buffered packets received in [t_from, t_to] (host seconds); also
        returns the absolute time of the take's t=0."""
        it = np.asarray(self._imu_t)
        ft = np.asarray(self._frm_t)
        im = (it >= t_from) & (it <= t_to)
        fm = (ft >= t_from) & (ft <= t_to)
        if im.sum() < 5 or fm.sum() < 50:
            raise TakeError("not enough data")
        fidx = np.flatnonzero(fm)
        n_per = np.array([len(self._frm_emg[i]) for i in fidx])
        take = take_from_streams(
            semg_dev_ms=np.repeat(np.asarray(self._frm_dev)[fidx], n_per),
            semg_host_s=np.repeat(ft[fidx], n_per),
            semg_counts=np.vstack([self._frm_emg[i] for i in fidx]),
            armband_counts=np.repeat(np.vstack([self._frm_arm[i] for i in fidx]), n_per, axis=0),
            imu_host_s=it[im],
            imu_values=np.vstack([self._imu_v[i] for i in np.flatnonzero(im)]),
        )
        t0 = it[im][0] - take.imu_t[0]
        return take, t0

    def _runs(self, active: np.ndarray, t_abs: np.ndarray):
        """Active stretches, merging pauses shorter than end_quiet_s."""
        idx = np.flatnonzero(active)
        if len(idx) == 0:
            return []
        gap = int(self.live.end_quiet_s * self.cfg.grid_fs)
        breaks = np.flatnonzero(np.diff(idx) > gap)
        starts = np.r_[idx[0], idx[breaks + 1]]
        ends = np.r_[idx[breaks], idx[-1]]
        return [(t_abs[a], t_abs[b]) for a, b in zip(starts, ends)]

    def _classify(self, t_start, t_end, now) -> GesturePrediction:
        take, _ = self._take(t_start - self.live.pre_s, min(now, t_end + self.live.post_s))
        p = prepare(take, self.cfg)
        proba = self.model.predict_proba([p])[0]
        k = int(np.argmax(proba))
        return GesturePrediction(
            label=self.classes[k], confidence=float(proba[k]),
            probabilities={c: float(v) for c, v in zip(self.classes, proba)},
            t_start=float(t_start), t_end=float(t_end),
            uncertain=bool(proba[k] < self.live.min_confidence),
            latency_s=float(now - t_end))

    def step(self) -> list:
        """Process what has arrived so far. Returns new GestureStarted / GesturePrediction events."""
        self._trim()
        now = self.now
        try:
            take, t0 = self._take()
        except TakeError:
            return []
        if take.duration < 2.0:
            return []
        p = prepare(take, self.cfg)
        # Boundaries use a rolling rest level (the resting signal drifts over minutes); the
        # classification below still goes through the training preprocessing unchanged.
        active = activity_mask(p.emg_env, p.xiao, self._detect_cfg,
                               rolling_quiet_level(p.emg_env, self.cfg, self.live.baseline_s))
        events = []
        for start, end in self._runs(active, p.t + t0):
            if start <= self._done_until:
                continue
            length = end - start
            quiet = now - end
            if quiet >= self.live.end_quiet_s or length >= self.live.max_gesture_s:
                self._done_until = end
                self._announced = None
                if length >= self.cfg.seg_min_s:
                    try:
                        events.append(self._classify(start, end, now))
                    except TakeError:
                        pass
            elif self._announced is None:
                self._announced = start
                events.append(GestureStarted(float(start)))
        return events


# ---- replay: run recorded takes through the live recogniser -------------------------------------
def _read_take_packets(take_dir: str):
    import json
    meta_p = os.path.join(take_dir, "metadata.json")
    meta = json.load(open(meta_p, encoding="utf-8")) if os.path.exists(meta_p) else {}
    files = os.listdir(take_dir)
    imu_f = meta.get("data_file") or next(f for f in files if f.endswith("_imu.csv"))
    semg_f = meta.get("semg_file") or next(f for f in files if f.endswith("_semg.csv"))
    imu = pd.read_csv(os.path.join(take_dir, imu_f))
    s = pd.read_csv(os.path.join(take_dir, semg_f))
    label = (meta.get("signing_label") or {}).get("sentence_id", "?")
    dev = s["device_timestamp_ms"].to_numpy(np.int64)
    starts = np.flatnonzero(np.r_[True, dev[1:] != dev[:-1]])
    bounds = np.r_[starts, len(s)]
    emg = s[SEMG_CH].to_numpy()
    arm = s[ARMBAND_IMU].to_numpy()
    host = s["host_receive_monotonic_ns"].to_numpy(np.int64)
    frames = [(int(host[a]), int(dev[a]), emg[a:b], arm[a]) for a, b in zip(bounds[:-1], bounds[1:])]
    imu_pk = list(zip(imu["host_receive_monotonic_ns"].to_numpy(np.int64), imu[XIAO_IMU].to_numpy()))
    return label, imu_pk, frames


def _rest_packets(imu_pk, frames, start_ns, start_dev_ms, length_s, tail_s=0.5):
    """`length_s` of rest made by repeating the quietest `tail_s` of a take (least sEMG and gyro
    activity), re-timed to start at start_ns / start_dev_ms. Fills the pause between replayed
    takes with real sensor noise instead of a hole in the data. (Not simply the take's last
    half-second: several recordings stop while the hand is still moving.)"""
    n = max(1, int(tail_s / 0.02))
    emg_act = np.array([np.std(f[2]) for f in frames])
    f_t = np.array([f[0] for f in frames], float)
    i_t = np.array([t for t, _ in imu_pk], float)
    gyro = np.array([np.linalg.norm(np.asarray(v)[3:6]) for _, v in imu_pk])
    gyro_at_f = np.interp(f_t, i_t, gyro)
    score = emg_act / (np.median(emg_act) + 1e-9) + gyro_at_f / (np.median(gyro) + 1e-9)
    mov = np.convolve(score, np.ones(n) / n, mode="valid") if len(score) >= n else score
    i0 = int(np.argmin(mov))
    tail_frm = frames[i0:i0 + n]
    lo, hi = tail_frm[0][0], tail_frm[-1][0]
    tail_imu = [(t, v) for t, v in imu_pk if lo <= t <= hi] or [imu_pk[int(np.argmin(gyro))]]
    out = []
    n_frames = int(length_s / 0.02)
    for i in range(n_frames):
        _, _, e, a = tail_frm[i % len(tail_frm)]
        out.append((start_ns + int(i * 0.02e9), "semg", (start_dev_ms + i * 20, e, a)))
    imu_dt = 0.1
    for i in range(int(length_s / imu_dt)):
        out.append((start_ns + int(i * imu_dt * 1e9), "imu", tail_imu[i % len(tail_imu)][1]))
    return out


def replay_take_dirs(rec: LiveRecognizer, take_dirs, pause_s: float = 3.0, step_s: float = 0.25):
    """Play take folders through `rec` as one continuous stream, with `pause_s` of rest between
    takes (as a signer pausing between signs), calling step() every `step_s` of stream time.
    Returns [(true_label, take_dir, t_start, t_end)] per take (stream seconds) and all events."""
    rec.reset()
    truth, events = [], []
    t_next_ns = None
    dev_next_ms = None
    next_step = None

    def feed(packets):
        nonlocal next_step, events
        for t, kind, v in packets:
            if kind == "imu":
                rec.push_imu(t, v)
            else:
                rec.push_semg_frame(t, v[0], v[1], v[2])
            if next_step is None:
                next_step = t / 1e9 + step_s
            while t / 1e9 >= next_step:
                events += rec.step()
                next_step += step_s

    prev = None
    for d in take_dirs:
        label, imu_pk, frames = _read_take_packets(d)
        first = min(imu_pk[0][0], frames[0][0])
        if prev is not None:
            rest = _rest_packets(*prev, start_ns=t_next_ns, start_dev_ms=dev_next_ms, length_s=pause_s)
            rest.sort(key=lambda x: x[0])
            feed(rest)
            t_next_ns += int(pause_s * 1e9)
            dev_next_ms += int(pause_s * 1000)
        shift = 0 if t_next_ns is None else t_next_ns - first
        dev_shift = 0 if dev_next_ms is None else dev_next_ms - frames[0][1]
        packets = [(t + shift, "imu", v) for t, v in imu_pk] + \
                  [(t + shift, "semg", (dv + dev_shift, e, a)) for t, dv, e, a in frames]
        packets.sort(key=lambda x: x[0])
        feed(packets)
        truth.append((label, d, packets[0][0] / 1e9, packets[-1][0] / 1e9))
        t_next_ns = packets[-1][0] + int(0.02e9)
        dev_next_ms = frames[-1][1] + dev_shift + 20
        prev = (imu_pk, frames)
    if prev is not None:  # rest after the last take so its gesture can finish
        rest = _rest_packets(*prev, start_ns=t_next_ns, start_dev_ms=dev_next_ms,
                             length_s=rec.live.end_quiet_s + 2 * step_s + 0.5)
        rest.sort(key=lambda x: x[0])
        feed(rest)
    return truth, events
