"""Tests on synthetic takes written in the recorder's file format, so they run without real data."""
import json
import os

import numpy as np
import pandas as pd
import pytest

from esl.config import Config
from esl.data import load_dataset, load_take_dir
from esl.evaluate import cross_validate
from esl.models import make_model
from esl.preprocess import prepare, quiet_window
from esl.split import make_split, select

CLASSES = ["FIST", "WAVE"]


def _write_take(root, cls, take, start, rng, squeeze_from_start=False):
    sid = f"take-{take:02d}_{start.strftime('%Y%m%dT%H%M%SZ')}_abcd{take:04d}"
    d = os.path.join(root, "P01", cls, sid)
    os.makedirs(d)
    dur = 6.0
    t0_ns = 10**12 + int(start.timestamp() * 1e9) % 10**12
    # sEMG: 10 samples per 20 ms frame at 500 Hz
    n_frames = int(dur / 0.02)
    n = n_frames * 10
    ts = np.arange(n) / 500
    active = (ts > 1.5) & (ts < 4.5)
    if squeeze_from_start:
        active = ts < 4.5
    amp = np.where(active, 25 if cls == "FIST" else 3, 1.0)
    emg = 127 + rng.normal(0, 1, (n, 8)) * amp[:, None] * np.linspace(1, 2, 8)
    emg = np.clip(np.round(emg), 0, 255).astype(int)
    frame = np.repeat(np.arange(n_frames), 10)
    s = pd.DataFrame(emg, columns=[f"ch{i}" for i in range(1, 9)])
    s.insert(0, "device_timestamp_ms", 5000 + frame * 20)
    s.insert(0, "host_receive_monotonic_ns", t0_ns + (frame * 20 + 30) * 10**6)
    s.insert(0, "host_receive_utc", "x")
    for c in ["accel_x", "accel_y", "accel_z", "gyro_x", "gyro_y", "gyro_z", "pitch", "roll", "yaw"]:
        s[c] = 127 + rng.integers(-2, 3, n)
    # XIAO IMU at 10 Hz
    ti = np.arange(0, dur, 0.1)
    gyro = np.zeros((len(ti), 3))
    if cls == "WAVE":
        gyro[:, 2] = np.where((ti > 1.5) & (ti < 4.5), 120 * np.sin(2 * np.pi * 1.0 * ti), 0)
    gyro += rng.normal(0, 1, gyro.shape)
    acc = np.tile([0.37, -0.47, 0.85], (len(ti), 1)) + rng.normal(0, 0.01, (len(ti), 3))
    imu = pd.DataFrame(np.c_[acc, gyro], columns=["accel_x_g", "accel_y_g", "accel_z_g", "gyro_x_dps", "gyro_y_dps", "gyro_z_dps"])
    imu.insert(0, "host_receive_monotonic_ns", t0_ns + (ti * 1e9).astype(np.int64))
    imu.insert(0, "host_receive_utc", "x")
    imu_f, semg_f = f"{cls}_P01_take-{take:02d}_imu.csv", f"{cls}_P01_take-{take:02d}_semg.csv"
    imu.to_csv(os.path.join(d, imu_f), index=False)
    s.to_csv(os.path.join(d, semg_f), index=False)
    json.dump(dict(data_file=imu_f, semg_file=semg_f, quality_status="pending",
                   session_start_utc=start.isoformat(),
                   signing_label=dict(sentence_id=cls, participant_code="P01", take=take)),
              open(os.path.join(d, "metadata.json"), "w"))
    return dict(session_dir=f"P01/{cls}/{sid}", data_file=imu_f, semg_file=semg_f, sentence_id=cls,
                gloss=f"G_{cls}", sentence_text="", participant_code="P01", take=take,
                quality_status="pending", packets_received=len(imu), semg_packets_received=n,
                malformed_packets_dropped=0, simulated=False,
                session_start_utc=start.isoformat(), session_end_utc=start.isoformat())


@pytest.fixture(scope="module")
def dataset(tmp_path_factory):
    root = str(tmp_path_factory.mktemp("sessions"))
    rng = np.random.default_rng(0)
    rows = []
    start = pd.Timestamp("2026-11-28T21:00:00Z")
    for cls in CLASSES:
        for k in range(1, 9):
            start += pd.Timedelta(seconds=30)
            rows.append(_write_take(root, cls, k, start, rng, squeeze_from_start=(cls == "FIST" and k == 1)))
    # an empty retry like FLAT_RAISE take-13 in the real data
    bad = dict(rows[0]); bad.update(packets_received=0, semg_packets_received=0)
    rows.append(bad)
    pd.DataFrame(rows).to_csv(os.path.join(root, "index.csv"), index=False)
    return root


def test_load_drops_empty_and_aligns_clocks(dataset):
    takes = load_dataset(dataset)
    assert len(takes) == 16
    t = takes[0]
    assert t.semg.shape[1] == 8 and t.imu.shape[1] == 6
    assert np.allclose(np.diff(t.semg_t), 1 / 500)
    assert np.all(np.abs(t.semg.mean(0)) < 2)  # uint8 offset removed, centred on 0


def test_segmentation_finds_gesture(dataset):
    cfg = Config()
    for t in load_dataset(dataset):
        p = prepare(t, cfg)
        assert p.seg_found
        a, b = p.t[p.seg[0]], p.t[p.seg[1] - 1]
        assert a < 2.0 and b > 4.0, (t.take_id, a, b)


def test_rest_level_ignores_squeeze_at_start():
    env = np.r_[np.full(200, 10.0), np.full(100, 1.0)]
    w = quiet_window(env[:, None].repeat(8, 1), 25)
    assert w.start >= 200


@pytest.mark.parametrize("model", ["logreg", "rf"])
def test_models_separate_classes(dataset, model):
    cfg = Config(model=model)
    prepared = [prepare(t, cfg) for t in load_dataset(dataset)]
    s, df = cross_validate(prepared, cfg, "chrono")
    assert s["accuracy"] >= 0.9
    assert len(df) == 16


def test_cnn_trains_and_predicts(dataset):
    cfg = Config(model="cnn")
    cfg.cnn["epochs"] = 5
    prepared = [prepare(t, cfg) for t in load_dataset(dataset)]
    y = np.array([p.take.label for p in prepared])
    m = make_model(cfg).fit(prepared, y)
    proba = m.predict_proba(prepared[:3])
    assert proba.shape == (3, 2) and np.allclose(proba.sum(1), 1, atol=1e-5)


def test_split_holds_out_last_takes(dataset):
    takes = load_dataset(dataset)
    split = make_split(takes, n_test=2, mode="last")
    assert split["n_test"] == 4 and split["n_train"] == 12
    assert not set(split["test"]) & set(split["train"])
    test = select(takes, split, "test")
    assert sorted(t.take for t in test) == [7, 7, 8, 8]  # the last two recorded of each class
    assert len(select(takes, split, "train")) == 12


def test_cli_split_train_test(dataset, tmp_path, capsys):
    from esl.__main__ import main
    sp, model = str(tmp_path / "split.json"), str(tmp_path / "m.joblib")
    main(["split", "--data", dataset, "--split-file", sp, "--n-test", "2"])
    with pytest.raises(SystemExit):  # refuses to overwrite the test set
        main(["split", "--data", dataset, "--split-file", sp])
    main(["train", "--data", dataset, "--split-file", sp, "--out", model])
    main(["test", "--data", dataset, "--split-file", sp, "--model", model, "--out", str(tmp_path)])
    s = json.load(open(tmp_path / "test_summary.json"))
    assert s["n_takes"] == 4 and s["trained_on_n"] == 12
    # a model trained on all takes must be refused by `test`
    main(["train", "--data", dataset, "--split-file", sp, "--out", model, "--all-takes"])
    with pytest.raises(SystemExit):
        main(["test", "--data", dataset, "--split-file", sp, "--model", model, "--out", str(tmp_path)])


def test_load_take_dir(dataset):
    d = os.path.join(dataset, "P01", "WAVE")
    take = load_take_dir(os.path.join(d, sorted(os.listdir(d))[0]))
    assert take.label == "WAVE" and take.semg.shape[1] == 8


# ---- live (streaming) recognition --------------------------------------------------------------
def test_rolling_quiet_level_follows_drift():
    from esl.preprocess import rolling_quiet_level
    cfg = Config()
    # rest level steps from 1 to 3 at frame 1000 (50 Hz grid -> 20 s); look-back 5 s
    env = np.r_[np.full(1000, 1.0), np.full(1000, 3.0)][:, None].repeat(8, 1) / 8
    q = rolling_quiet_level(env, cfg, lookback_s=5.0)
    assert q.shape == (2000,)
    assert np.isclose(q[900], 1.0, atol=1e-6)      # before the step
    assert np.isclose(q[1100], 1.0, atol=1e-6)     # the step is still within the look-back
    assert np.isclose(q[1999], 3.0, atol=1e-6)     # 5 s later it has moved to the new level


def test_take_from_streams_matches_recorded_take(dataset):
    from esl.data import take_from_streams
    from esl.live import _read_take_packets
    d = os.path.join(dataset, "P01", "FIST")
    take_dir = os.path.join(d, sorted(os.listdir(d))[1])
    ref = load_take_dir(take_dir)
    _, imu_pk, frames = _read_take_packets(take_dir)
    n_per = [len(f[2]) for f in frames]
    take = take_from_streams(
        semg_dev_ms=np.repeat([f[1] for f in frames], n_per),
        semg_host_s=np.repeat([f[0] / 1e9 for f in frames], n_per),
        semg_counts=np.vstack([f[2] for f in frames]),
        armband_counts=np.repeat(np.vstack([f[3] for f in frames]), n_per, axis=0),
        imu_host_s=np.array([t / 1e9 for t, _ in imu_pk]),
        imu_values=np.vstack([v for _, v in imu_pk]))
    assert np.allclose(take.semg, ref.semg)
    assert np.allclose(take.imu, ref.imu)
    assert np.allclose(take.semg_t - take.semg_t[0], ref.semg_t - ref.semg_t[0])


def test_live_replay_detects_each_gesture_once(dataset, tmp_path):
    from esl.live import GesturePrediction, GestureStarted, LiveRecognizer, replay_take_dirs
    from esl.split import make_split
    cfg = Config()
    takes = load_dataset(dataset)
    split = make_split(takes, n_test=2, mode="last")
    train = select(takes, split, "train")
    model = make_model(cfg).fit([prepare(t, cfg) for t in train], np.array([t.label for t in train]))
    dirs = [os.path.join(dataset, s) for s in split["test"]]
    rec = LiveRecognizer(model, cfg)
    truth, events = replay_take_dirs(rec, dirs, pause_s=3.0)
    preds = [e for e in events if isinstance(e, GesturePrediction)]
    assert len(preds) == len(truth) == 4
    assert sum(isinstance(e, GestureStarted) for e in events) == 4
    for (label, _, a, b), p in zip(truth, preds):
        assert a <= p.t_start < p.t_end <= b
        assert p.label == label
        assert 0 <= p.latency_s < rec.live.end_quiet_s + 1.0


def test_live_quiet_stream_gives_no_events(dataset):
    from esl.live import LiveRecognizer
    cfg = Config()
    takes = load_dataset(dataset)
    model = make_model(cfg).fit([prepare(t, cfg) for t in takes], np.array([t.label for t in takes]))
    rec = LiveRecognizer(model, cfg)
    rng = np.random.default_rng(1)
    events = []
    for i in range(500):  # 10 s of rest
        ns = 10**12 + i * 20_000_000
        rec.push_semg_frame(ns, i * 20, 127 + rng.integers(-1, 2, (10, 8)), np.full(9, 127))
        if i % 5 == 0:
            rec.push_imu(ns, [0.37, -0.47, 0.85, *rng.normal(0, 1, 3)])
        if i % 12 == 0:
            events += rec.step()
    assert events == []
