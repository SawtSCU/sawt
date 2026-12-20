"""Live ESL sign recognition for the collector, using a model trained with `tools/esl-model`.

What it does
    While a recording runs, every decoded XIAO IMU packet and BT-11 sEMG frame is also handed to
    `esl.live.LiveRecognizer`, which finds where a sign starts and ends in the stream and
    classifies each finished sign. After Stop, the saved take can also be classified as a whole,
    exactly as `sawt-esl predict` would.

How it works
    The BLE callbacks run on the collector's asyncio thread and must never wait on the model, so
    they only append packets to a queue (`feed_imu` / `feed_semg_frame`). A single worker thread
    owns the recognizer: every `step_s` it drains the queue into it, calls `step()`, and passes
    the resulting events to `on_event` (called on the worker thread; the GUI forwards them to Tk
    through its UiMessage queue). Timing comes from the packets' host monotonic timestamps, the
    same clock the CSV files record, so live results match a replay of the saved take.

    The `esl` package is optional for the collector: install it with
    `pip install -e ../esl-model`. Without it, `esl_import_error()` explains what is missing and
    the GUI disables the panel instead of failing to start.

How to test
    `pytest tests/test_inference.py` (skipped when `esl` is not installed).
"""

from __future__ import annotations

import collections
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable

from sawt_ble_collector.protocol import ImuSample, SemgBt11Frame

ENV_MODEL_PATH = "SAWT_ESL_MODEL"  # optional: model bundle to load when the GUI starts


def esl_import_error() -> str | None:
    """None when the `esl` package (tools/esl-model) can be imported, else a readable reason."""
    try:
        import esl.live  # noqa: F401
    except ImportError as exc:
        return (
            f"ESL model package not installed ({exc}). "
            "Install it with: pip install -e ../esl-model"
        )
    return None


def imu_values(sample: ImuSample) -> tuple[float, float, float, float, float, float]:
    """XIAO packet -> accel x,y,z (g), gyro x,y,z (deg/s), the units of the *_imu.csv columns."""
    return (
        sample.accel_x_g, sample.accel_y_g, sample.accel_z_g,
        sample.gyro_x_dps, sample.gyro_y_dps, sample.gyro_z_dps,
    )


def semg_frame_arrays(frame: SemgBt11Frame) -> tuple[list[tuple[int, ...]], tuple[int, ...]]:
    """BT-11 frame -> (10 x 8 raw sEMG counts, 9 armband values) in the *_semg.csv column order
    (accel xyz, gyro xyz, pitch, roll, yaw)."""
    samples = [tuple(s.channels) for s in frame.samples]
    armband = (*frame.accel_xyz, *frame.gyro_xyz, *frame.angles_pry)
    return samples, armband


@dataclass(frozen=True, slots=True)
class TakePrediction:
    """Result of classifying one saved take as a whole."""

    label: str
    confidence: float
    probabilities: dict[str, float]
    segment_found: bool  # False: no clear gesture found, the whole take was classified


class LiveInference:
    """Runs a trained ESL model on the live packet stream in a background thread.

    Raises ImportError (with install instructions) if `esl` is missing, and whatever
    `joblib.load` raises if `model_path` is not a model bundle from `sawt-esl train`.
    """

    def __init__(
        self,
        model_path: str | Path,
        on_event: Callable[[Any], None],
        *,
        step_s: float = 0.25,
        live_config: Any = None,
    ) -> None:
        reason = esl_import_error()
        if reason:
            raise ImportError(reason)
        from esl.live import LiveRecognizer, load_bundle

        self.model_path = Path(model_path)
        self.model, self.cfg, bundle = load_bundle(str(self.model_path))
        self.trained_on = len(bundle.get("trained_on") or [])  # number of takes it was trained on
        self._recognizer = LiveRecognizer(self.model, self.cfg, live_config)
        self.classes: list[str] = list(self._recognizer.classes)
        self.live_config = self._recognizer.live
        self._on_event = on_event
        self._step_s = step_s
        self._pending: collections.deque = collections.deque(maxlen=4096)  # bounded, drop-oldest on stall
        self.dropped_events: int = 0
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.last_error: str | None = None

    # ---- producer side (BLE thread) ------------------------------------------------------------
    def feed_imu(self, sample: ImuSample, host_monotonic_ns: int) -> None:
        if len(self._pending) == self._pending.maxlen:
            self.dropped_events += 1
        self._pending.append(("imu", host_monotonic_ns, imu_values(sample)))

    def feed_semg_frame(self, frame: SemgBt11Frame, host_monotonic_ns: int) -> None:
        samples, armband = semg_frame_arrays(frame)
        if samples:
            if len(self._pending) == self._pending.maxlen:
                self.dropped_events += 1
            self._pending.append(("semg", host_monotonic_ns, (frame.timestamp_ms, samples, armband)))

    # ---- worker --------------------------------------------------------------------------------
    def start(self) -> None:
        """Start a fresh stream (clears anything buffered from a previous recording)."""
        self.stop()
        self._pending.clear()
        self._recognizer.reset()
        self.last_error = None
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, name="esl-live", daemon=True)
        self._thread.start()

    def stop(self, timeout: float = 2.0) -> None:
        """Stop the worker after one last step, so a sign finished just before Stop is still
        reported if enough quiet followed it."""
        if self._thread is None:
            return
        self._stop.set()
        self._thread.join(timeout)
        self._thread = None

    def _drain(self) -> None:
        rec = self._recognizer
        while self._pending:
            kind, ns, payload = self._pending.popleft()
            if kind == "imu":
                rec.push_imu(ns, payload)
            else:
                device_ms, samples, armband = payload
                rec.push_semg_frame(ns, device_ms, samples, armband)

    def step_once(self) -> list:
        """Drain queued packets and run one recognition step (what the worker does each tick)."""
        self._drain()
        events = self._recognizer.step()
        for event in events:
            self._on_event(event)
        return events

    def _run(self) -> None:
        while True:
            stopping = self._stop.wait(self._step_s)
            try:
                self.step_once()
            except Exception as exc:  # noqa: BLE001 - keep recording even if inference fails
                if self.last_error is None:
                    self.last_error = f"{type(exc).__name__}: {exc}"
                    self._on_event(exc)
            if stopping:
                return

    # ---- whole take ------------------------------------------------------------------------------
    def classify_take(self, session_dir: str | Path) -> TakePrediction:
        """Classify a saved take folder (CSV files + metadata.json) as one sign, like
        `sawt-esl predict`. Raises esl.data.TakeError if the take is empty or too short."""
        from esl.data import load_take_dir
        from esl.preprocess import prepare

        prepared = prepare(load_take_dir(str(session_dir)), self.cfg)
        proba = self.model.predict_proba([prepared])[0]
        best = int(proba.argmax())
        return TakePrediction(
            label=self.classes[best],
            confidence=float(proba[best]),
            probabilities={c: float(p) for c, p in zip(self.classes, proba)},
            segment_found=bool(prepared.seg_found),
        )


def wait_for(condition: Callable[[], bool], timeout: float = 5.0, poll: float = 0.02) -> bool:
    """Small helper for tests and scripts: poll `condition` until true or `timeout` seconds."""
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if condition():
            return True
        time.sleep(poll)
    return condition()
