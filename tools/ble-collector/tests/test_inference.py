"""Live sign recognition in the collector (needs the optional `esl` package from tools/esl-model).

A tiny model is trained on synthetic FIST (strong sEMG) and WAVE (wrist rotation) signs, then a
continuous stream of decoded BLE packets is pushed through `LiveInference` and the GUI.
"""

from __future__ import annotations

from pathlib import Path
import tkinter as tk

import pytest

pytest.importorskip("esl.live", reason="ESL model package not installed (pip install -e ../esl-model)")

import joblib  # noqa: E402  (installed with esl)
import numpy as np  # noqa: E402
from esl.config import Config  # noqa: E402
from esl.data import take_from_streams  # noqa: E402
from esl.live import GesturePrediction, GestureStarted  # noqa: E402
from esl.models import make_model  # noqa: E402
from esl.preprocess import prepare  # noqa: E402

from sawt_ble_collector.gui import SawtCollectorApp, UiMessage  # noqa: E402
from sawt_ble_collector.inference import (  # noqa: E402
    LiveInference,
    imu_values,
    semg_frame_arrays,
    wait_for,
)
from sawt_ble_collector.protocol import ImuSample, SemgBt11Frame, SemgSample  # noqa: E402
from sawt_ble_collector.storage import SEMG_CSV_COLUMNS  # noqa: E402


def _stream(signs: list[tuple[str, float, float]], duration: float, rng, t0_ns: int = 10**12):
    """Decoded packets for a stream with `signs` = [(label, start_s, end_s)]: BT-11 frames every
    20 ms (10 samples x 8 ch) and XIAO packets every 100 ms, as (host_ns, packet)."""
    packets = []
    for i in range(int(duration / 0.02)):
        t = i * 0.02
        amp = 1.0
        for label, a, b in signs:
            if a <= t < b:
                amp = 25.0 if label == "FIST" else 3.0
        counts = 127 + rng.normal(0, 1, (10, 8)) * amp * np.linspace(1, 2, 8)
        counts = np.clip(np.round(counts), 0, 255).astype(int)
        frame = SemgBt11Frame(
            length=95, timestamp_ms=5000 + 20 * i,
            accel_xyz=(127, 127, 127), gyro_xyz=(127, 127, 127), angles_pry=(127, 127, 127),
            samples=tuple(SemgSample(channels=tuple(int(v) for v in row)) for row in counts),
            battery_level=90,
        )
        packets.append((t0_ns + int((t + 0.03) * 1e9), frame))
    for i in range(int(duration / 0.1)):
        t = i * 0.1
        gz = rng.normal(0, 1)
        for label, a, b in signs:
            if label == "WAVE" and a <= t < b:
                gz += 120 * np.sin(2 * np.pi * t)
        acc = np.array([0.37, -0.47, 0.85]) + rng.normal(0, 0.01, 3)
        gyro = np.r_[rng.normal(0, 1, 2), gz]
        sample = ImuSample(*(int(round(v * 1000)) for v in acc), *(int(round(v * 10)) for v in gyro))
        packets.append((t0_ns + int(t * 1e9), sample))
    packets.sort(key=lambda p: p[0])
    return packets


def _to_take(packets, label):
    frames = [(ns, p) for ns, p in packets if isinstance(p, SemgBt11Frame)]
    imu = [(ns, p) for ns, p in packets if isinstance(p, ImuSample)]
    emg = [semg_frame_arrays(f) for _, f in frames]
    return take_from_streams(
        semg_dev_ms=np.repeat([f.timestamp_ms for _, f in frames], 10),
        semg_host_s=np.repeat([ns / 1e9 for ns, _ in frames], 10),
        semg_counts=np.vstack([e[0] for e in emg]),
        armband_counts=np.repeat(np.array([e[1] for e in emg]), 10, axis=0),
        imu_host_s=np.array([ns / 1e9 for ns, _ in imu]),
        imu_values=np.array([imu_values(s) for _, s in imu]),
        label=label,
    )


@pytest.fixture(scope="module")
def model_path(tmp_path_factory) -> Path:
    rng = np.random.default_rng(0)
    cfg = Config()
    prepared, labels = [], []
    for label in ("FIST", "WAVE"):
        for k in range(6):
            take = _to_take(_stream([(label, 1.5, 4.5)], 6.0, rng, t0_ns=10**12 + k * 10**10), label)
            prepared.append(prepare(take, cfg))
            labels.append(label)
    model = make_model(cfg).fit(prepared, np.array(labels))
    path = tmp_path_factory.mktemp("model") / "esl_model.joblib"
    joblib.dump(dict(version="test", config=cfg.to_dict(), model=model,
                     trained_on=[f"t{i}" for i in range(len(labels))]), path)
    return path


def _feed(live: LiveInference, packets) -> None:
    for ns, p in packets:
        if isinstance(p, ImuSample):
            live.feed_imu(p, ns)
        else:
            live.feed_semg_frame(p, ns)


def test_adapters_use_csv_units_and_column_order() -> None:
    sample = ImuSample(370, -470, 850, 15, -20, 1200)
    assert imu_values(sample) == pytest.approx((0.37, -0.47, 0.85, 1.5, -2.0, 120.0))
    frame = SemgBt11Frame(
        length=95, timestamp_ms=0, accel_xyz=(1, 2, 3), gyro_xyz=(4, 5, 6), angles_pry=(7, 8, 9),
        samples=tuple(SemgSample(channels=tuple(range(r, r + 8))) for r in range(10)),
        battery_level=50,
    )
    samples, armband = semg_frame_arrays(frame)
    assert len(samples) == 10 and samples[2] == tuple(range(2, 10))
    # same order as the accel_x..yaw columns of the saved *_semg.csv
    assert SEMG_CSV_COLUMNS[-9:] == ("accel_x", "accel_y", "accel_z", "gyro_x", "gyro_y", "gyro_z",
                                 "pitch", "roll", "yaw")
    assert armband == (1, 2, 3, 4, 5, 6, 7, 8, 9)


def test_live_inference_recognises_signs_in_stream(model_path: Path) -> None:
    events = []
    live = LiveInference(model_path, events.append, step_s=0.05)
    assert live.classes == ["FIST", "WAVE"] and live.trained_on == 12
    packets = _stream([("FIST", 1.5, 4.5), ("WAVE", 8.0, 11.0)], 15.0, np.random.default_rng(1))
    live.start()
    _feed(live, packets)
    preds = lambda: [e for e in events if isinstance(e, GesturePrediction)]  # noqa: E731
    assert wait_for(lambda: len(preds()) == 2, timeout=20)
    live.stop()
    assert [p.label for p in preds()] == ["FIST", "WAVE"]
    assert live.last_error is None


def test_live_inference_steps_as_packets_arrive(model_path: Path) -> None:
    """Driven step by step (as the worker does every 0.25 s): the start of a sign is announced
    while it is still going, and the prediction follows once the hand has rested."""
    events = []
    live = LiveInference(model_path, events.append)
    packets = _stream([("FIST", 2.0, 5.0)], 9.0, np.random.default_rng(2))
    t0 = packets[0][0]
    next_step = 0.25
    started_at = predicted_at = None
    for ns, p in packets:
        _feed(live, [(ns, p)])
        t = (ns - t0) / 1e9
        if t >= next_step:
            next_step += 0.25
            for e in live.step_once():
                if isinstance(e, GestureStarted) and started_at is None:
                    started_at = t
                if isinstance(e, GesturePrediction):
                    predicted_at, label = t, e.label
    assert started_at is not None and 2.0 <= started_at < 5.0
    assert predicted_at is not None and 5.0 < predicted_at < 5.0 + live.live_config.end_quiet_s + 1.0
    assert label == "FIST"


def test_classify_saved_take(model_path: Path, tmp_path: Path) -> None:
    """Whole-take classification of a folder in the collector's CSV format."""
    import csv
    import json

    packets = _stream([("FIST", 1.5, 4.5)], 6.0, np.random.default_rng(3))
    d = tmp_path / "take-01"
    d.mkdir()
    with open(d / "x_imu.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["host_receive_utc", "host_receive_monotonic_ns", "accel_x_g", "accel_y_g",
                    "accel_z_g", "gyro_x_dps", "gyro_y_dps", "gyro_z_dps"])
        for ns, p in packets:
            if isinstance(p, ImuSample):
                w.writerow(["x", ns, *imu_values(p)])
    with open(d / "x_semg.csv", "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(SEMG_CSV_COLUMNS)
        for ns, p in packets:
            if isinstance(p, SemgBt11Frame):
                samples, armband = semg_frame_arrays(p)
                for row in samples:
                    w.writerow(["x", ns, p.timestamp_ms, *row, *armband])
    (d / "metadata.json").write_text(json.dumps(dict(
        data_file="x_imu.csv", semg_file="x_semg.csv",
        signing_label=dict(sentence_id="FIST", participant_code="P01", take=1))))
    live = LiveInference(model_path, lambda e: None)
    result = live.classify_take(d)
    assert result.label == "FIST" and result.segment_found and result.confidence > 0.5


def test_gui_panel_loads_model_and_shows_predictions(model_path: Path) -> None:
    try:
        root = tk.Tk()
    except tk.TclError as exc:
        pytest.skip(f"Tkinter display not available: {exc}")
    root.withdraw()
    try:
        app = SawtCollectorApp(root)
        assert not app.load_model(model_path.parent / "missing.joblib")
        assert app.load_model(model_path)
        assert set(app._class_bars) == {"FIST", "WAVE"}
        assert "2 signs" in app.model_var.get()

        app._live_t0 = 100.0
        app.handle_ui_message(UiMessage("live_started", GestureStarted(101.0)))
        assert app.sign_var.get() == "…"
        app.handle_ui_message(UiMessage("live_prediction", GesturePrediction(
            label="WAVE", confidence=0.9, probabilities={"FIST": 0.1, "WAVE": 0.9},
            t_start=101.0, t_end=103.0, uncertain=False, latency_s=2.3)))
        assert app.sign_var.get() == "WAVE"
        assert app._class_bars["WAVE"][0]["value"] == pytest.approx(90)
        app.handle_ui_message(UiMessage("live_prediction", GesturePrediction(
            label="FIST", confidence=0.55, probabilities={"FIST": 0.55, "WAVE": 0.45},
            t_start=105.0, t_end=106.0, uncertain=True, latency_s=2.3)))
        assert app.sign_var.get() == "FIST?"
        log = app.log_text.get("1.0", tk.END)
        assert "Sign: WAVE 90%" in log and "(uncertain)" in log
    finally:
        root.destroy()


def test_gui_live_demo_recording_is_not_saved(model_path: Path, tmp_path: Path) -> None:
    """Simulated recording with live recognition and 'Live demo' on: the model gets the packets,
    the whole take is classified after Stop, and nothing is left on disk."""
    try:
        root = tk.Tk()
    except tk.TclError as exc:
        pytest.skip(f"Tkinter display not available: {exc}")
    root.withdraw()
    try:
        app = SawtCollectorApp(root)
        assert app.load_model(model_path)
        app.simulate_var.set(True)
        app.live_demo_var.set(True)
        app.output_dir_var.set(str(tmp_path / "sessions"))
        app.sentence_id_var.set("FIST")

        def pump(until, timeout):
            def check():
                root.update()
                return until()
            return wait_for(check, timeout=timeout, poll=0.05)

        app.start_recording()
        demo_dir = app._live_demo_dir
        assert demo_dir is not None and demo_dir.exists()
        assert pump(lambda: app._packets_count > 10 and app._semg_packets_count > 100, 15)
        app.stop_recording()
        log = lambda: app.log_text.get("1.0", tk.END)  # noqa: E731
        assert pump(lambda: "Demo take" in log(), 20), log()
        assert "take not saved" in log()
        assert not demo_dir.exists()
        assert not (tmp_path / "sessions").exists()
        assert app._last_session_dir is None
    finally:
        root.destroy()
