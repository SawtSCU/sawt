"""Per-session ring buffer, word stabilization, and pluggable streaming word models."""

from __future__ import annotations

import json
import time
import warnings
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Protocol

import numpy as np
from esl.live import load_bundle
from esl.mobile import model_version
from esl.wire import GRID_HZ, SEMG_CHANNELS, SEMG_HZ, prepared_from_payload
from sklearn.exceptions import InconsistentVersionWarning

from .stream_protocol import StreamSpec

REST_LABELS = frozenset({"REST", "BLANK", "SILENCE"})


def load_phrases(path: Path) -> dict[str, str]:
    """Load gloss -> Egyptian Arabic text map, ignoring metadata keys starting with '_'."""
    data = json.loads(path.read_text(encoding="utf-8"))
    return {k: v for k, v in data.items() if not k.startswith("_")}


class RingBuffer2D:
    """Fixed-capacity float32 circular buffer for (samples, channels) rows."""

    def __init__(self, capacity: int, channels: int):
        self._buf = np.zeros((capacity, channels), dtype=np.float32)
        self._cap = capacity
        self._pos = 0
        self._size = 0
        self.total_rows = 0

    def append(self, rows: np.ndarray) -> None:
        n = rows.shape[0]
        if n == 0:
            return
        self.total_rows += n
        if n >= self._cap:
            self._buf[:] = rows[-self._cap :]
            self._pos = 0
            self._size = self._cap
            return
        end = self._pos + n
        if end <= self._cap:
            self._buf[self._pos : end] = rows
        else:
            first = self._cap - self._pos
            self._buf[self._pos :] = rows[:first]
            self._buf[: n - first] = rows[first:]
        self._pos = end % self._cap
        self._size = min(self._size + n, self._cap)

    def snapshot(self) -> np.ndarray:
        if self._size == 0:
            return np.empty((0, self._buf.shape[1]), dtype=np.float32)
        if self._size < self._cap:
            return self._buf[: self._size].copy()
        return np.concatenate((self._buf[self._pos :], self._buf[: self._pos]), axis=0)


@dataclass(frozen=True)
class StepPrediction:
    label: str | None
    text: str | None
    confidence: float


@dataclass(frozen=True)
class WordEvent:
    event_type: str  # "partial" | "final"
    word_id: int
    word: str
    gloss: str
    confidence: float


@dataclass
class SessionState:
    spec: StreamSpec
    semg: RingBuffer2D
    imu: RingBuffer2D
    last_seq: int = -1
    dropped_chunks: int = 0
    chunks_received: int = 0
    extra: dict[str, Any] = field(default_factory=dict)


class WordStabilizer:
    """Converts per-hop predictions into deduplicated `partial` and `final` word events."""

    def __init__(
        self,
        *,
        min_partial_conf: float = 0.55,
        min_final_conf: float = 0.85,
        confirm_hops: int = 2,
        cooldown_s: float = 0.6,
    ):
        self._min_partial = min_partial_conf
        self._min_final = min_final_conf
        self._confirm_hops = confirm_hops
        self._cooldown_s = cooldown_s

        self._word_id = 1
        self._streak_label: str | None = None
        self._streak_count = 0
        self._last_partial_label: str | None = None
        self._last_partial_conf = 0.0
        self._committed_label: str | None = None
        self._committed_at = -1.0

    def update(self, pred: StepPrediction, now: float | None = None) -> WordEvent | None:
        ts = time.monotonic() if now is None else now
        label = pred.label
        if label is None or label in REST_LABELS or pred.text is None:
            self._streak_label = None
            self._streak_count = 0
            self._last_partial_label = None
            self._committed_label = None
            return None

        if pred.confidence < self._min_partial:
            self._streak_label = None
            self._streak_count = 0
            return None

        if label == self._committed_label:
            if (ts - self._committed_at) < self._cooldown_s:
                return None
            return None

        if label == self._streak_label:
            self._streak_count += 1
        else:
            self._streak_label = label
            self._streak_count = 1

        if self._streak_count >= self._confirm_hops and pred.confidence >= self._min_final:
            wid = self._word_id
            self._word_id += 1
            self._committed_label = label
            self._committed_at = ts
            self._streak_label = None
            self._streak_count = 0
            self._last_partial_label = None
            return WordEvent("final", wid, pred.text, label, round(pred.confidence, 4))

        if label != self._last_partial_label or pred.confidence > self._last_partial_conf + 0.05:
            self._last_partial_label = label
            self._last_partial_conf = pred.confidence
            return WordEvent("partial", self._word_id, pred.text, label, round(pred.confidence, 4))
        return None


class StreamingWordModel(Protocol):
    model_version: str

    def accepts(self, spec: StreamSpec) -> tuple[bool, str | None]: ...
    def create_session_state(self, spec: StreamSpec) -> SessionState: ...
    def infer_step(self, state: SessionState) -> StepPrediction: ...


class StubStreamingModel:
    """Deterministic stub for exercising the WebSocket pipeline without a trained model."""

    model_version = "stub-stream"

    def __init__(self, phrases: dict[str, str], delay_ms: int = 0):
        self._gloss, self._text = next(iter(phrases.items()), ("STUB", "أهلاً"))
        self._delay_s = delay_ms / 1000

    def accepts(self, spec: StreamSpec) -> tuple[bool, str | None]:
        return True, None

    def create_session_state(self, spec: StreamSpec) -> SessionState:
        return SessionState(
            spec=spec,
            semg=RingBuffer2D(int(spec.semg_hz * 2.5), spec.semg_channels),
            imu=RingBuffer2D(int(spec.imu_hz * 2.5), spec.imu_channels),
        )

    def infer_step(self, state: SessionState) -> StepPrediction:
        if self._delay_s:
            time.sleep(self._delay_s)
        if state.semg.total_rows == 0 and state.imu.total_rows == 0:
            return StepPrediction(None, None, 0.0)
        return StepPrediction(self._gloss, self._text, 0.96)


def _moving_rms_50hz(semg: np.ndarray, grid_len: int) -> np.ndarray:
    """100 ms moving RMS of 500 Hz sEMG, resampled onto the 50 Hz grid."""
    win = max(1, SEMG_HZ // 10)  # 50 samples = 100 ms
    sq = semg.astype(np.float64) ** 2
    kernel = np.ones(win, dtype=np.float64) / win
    rms = np.column_stack([np.sqrt(np.convolve(sq[:, c], kernel, mode="same")) for c in range(sq.shape[1])])
    step = SEMG_HZ // GRID_HZ
    env = rms[::step]
    if len(env) >= grid_len:
        return env[:grid_len]
    pad = np.repeat(env[-1:], grid_len - len(env), axis=0)
    return np.vstack((env, pad))


class EslBundleStreamingModel:
    """Adapts a trained `tools/esl-model` joblib bundle to the streaming word interface.

    Expects `semg`: 8 ch @ 500 Hz and `imu`: 15 ch (6 XIAO + 9 armband) @ 50 Hz.
    Computes the 50 Hz sEMG RMS envelope directly from the buffered 500 Hz sEMG.
    """

    def __init__(self, bundle_path: str | Path, phrases: dict[str, str], window_s: float = 4.0):
        path = Path(bundle_path)
        with warnings.catch_warnings():
            warnings.simplefilter("error", InconsistentVersionWarning)
            self._model, self._cfg, _ = load_bundle(str(path))
        self._classes = [str(c) for c in self._model.classes_]
        self._phrases = phrases
        self._window_s = window_s
        self.model_version = model_version(path, self._cfg)
        self._expected_imu_ch = 0
        if "xiao" in self._cfg.streams:
            self._expected_imu_ch += 6
        if "armband" in self._cfg.streams:
            self._expected_imu_ch += 9

    def accepts(self, spec: StreamSpec) -> tuple[bool, str | None]:
        if spec.semg_hz != SEMG_HZ or spec.semg_channels != SEMG_CHANNELS:
            return False, f"model expects semg {SEMG_HZ} Hz x {SEMG_CHANNELS} ch"
        if spec.imu_hz != GRID_HZ or spec.imu_channels != self._expected_imu_ch:
            return False, f"model expects imu {GRID_HZ} Hz x {self._expected_imu_ch} ch"
        return True, None

    def create_session_state(self, spec: StreamSpec) -> SessionState:
        return SessionState(
            spec=spec,
            semg=RingBuffer2D(int(spec.semg_hz * self._window_s), spec.semg_channels),
            imu=RingBuffer2D(int(spec.imu_hz * self._window_s), spec.imu_channels),
        )

    def infer_step(self, state: SessionState) -> StepPrediction:
        semg = state.semg.snapshot()
        imu = state.imu.snapshot()
        # Need at least 1.0 s of buffered data for stable feature extraction.
        if len(semg) < SEMG_HZ or len(imu) < GRID_HZ:
            return StepPrediction(None, None, 0.0)
        grid_len = min(len(imu), len(semg) // (SEMG_HZ // GRID_HZ))
        if grid_len < GRID_HZ:
            return StepPrediction(None, None, 0.0)

        semg_aligned = semg[-(grid_len * (SEMG_HZ // GRID_HZ)) :]
        imu_aligned = imu[-grid_len:]
        env = _moving_rms_50hz(semg_aligned, grid_len)
        grid = np.hstack((env, imu_aligned))

        if "armband" not in self._cfg.streams:
            # prepared_from_payload always slices 23 grid cols; pad absent armband cols with 0.
            grid = np.hstack((grid, np.zeros((grid_len, 9), dtype=np.float64)))

        prepared = prepared_from_payload(semg_aligned.astype(np.float64), grid.astype(np.float64), self._cfg)
        proba = self._model.predict_proba([prepared])[0]
        k = int(np.argmax(proba))
        label = self._classes[k]
        return StepPrediction(label, self._phrases.get(label, label), float(proba[k]))
