"""Tests for framed IMU protocol, GapTracker, ClockMap, and decoupled dual pipeline."""

from __future__ import annotations

import asyncio
import csv
import json
from pathlib import Path
import random

import pytest

from sawt_ble_collector.ble_client import collect_dual_from_clients
from sawt_ble_collector.decoders import ImuStreamDecoder
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    IMU_CONTRACT_VERSION,
    ImuSample,
    PacketDecodeError,
    decode_imu_frame,
    encode_imu_frame,
)
from sawt_ble_collector.simulator import (
    SimulatedSemgProGattServer,
    SimulatedXiaoImuGattServer,
    synthesize_xiao_imu_sample,
)
from sawt_ble_collector.timing import ClockMap, GapTracker


def test_imu_1khz_frame_roundtrip_and_probe() -> None:
    # Probe frame (N = 0): returns probe with raw_length, no exception.
    probe = encode_imu_frame(0, 0, 0, (), probe_length=244)
    assert len(probe) == 244
    decoded_probe = decode_imu_frame(probe)
    assert decoded_probe.is_probe
    assert decoded_probe.n_samples == 0
    assert decoded_probe.raw_length == 244
    assert decoded_probe.samples == ()

    # Data frames for N = 1, 16, 19.
    for n in (1, 16, 19):
        samples = tuple(synthesize_xiao_imu_sample(i) for i in range(n))
        raw = encode_imu_frame(42, 1000, 123456, samples)
        assert len(raw) == 12 + 12 * n
        frame = decode_imu_frame(raw)
        assert not frame.is_probe
        assert frame.n_samples == n
        assert frame.frame_ctr == 42
        assert frame.first_idx == 1000
        assert frame.t0_us == 123456
        assert frame.samples == samples

    # Invalid magic or truncated length must raise PacketDecodeError.
    with pytest.raises(PacketDecodeError):
        decode_imu_frame(b"\x00" * 24)
    with pytest.raises(PacketDecodeError):
        decode_imu_frame(probe[:11])
    bad_len = bytearray(encode_imu_frame(1, 0, 0, (ImuSample(1, 2, 3, 4, 5, 6),)))
    bad_len.append(0)
    with pytest.raises(PacketDecodeError):
        decode_imu_frame(bytes(bad_len))


def test_gap_tracker_distinguishes_ble_loss_vs_skipped_ticks_and_wraps() -> None:
    gt = GapTracker()

    # Frame 65535 -> 0 (wraparound, contiguous, no loss)
    ev0 = gt.update(frame_ctr=65535, first_idx=0xFFFFFFF0, n_samples=16)
    assert not ev0.has_loss
    ev1 = gt.update(frame_ctr=0, first_idx=0, n_samples=19)
    assert not ev1.has_loss
    assert not gt.has_loss

    # Contiguous frame_ctr (0 -> 1), but first_idx jumped by 4 -> board skipped 4 ticks
    ev2 = gt.update(frame_ctr=1, first_idx=23, n_samples=19)
    assert ev2.frames_lost == 0
    assert ev2.samples_skipped == 4
    assert ev2.samples_lost_in_frames == 0

    # frame_ctr jumped by 2 (1 -> 4), first_idx jumped by 38 -> 2 frames lost on BLE link
    ev3 = gt.update(frame_ctr=4, first_idx=80, n_samples=19)
    assert ev3.frames_lost == 2
    assert ev3.samples_skipped == 0
    assert ev3.samples_lost_in_frames == 38

    assert gt.frames_received == 4
    assert gt.frames_lost == 2
    assert gt.samples_skipped == 4
    assert gt.samples_lost_in_frames == 38


def test_clock_map_wrap_and_dual_device_alignment_with_drift() -> None:
    rng = random.Random(12345)
    imu_clock = ClockMap(wrap_us=1 << 32)
    semg_clock = ClockMap(wrap_us=(1 << 32) * 1000)

    # Simulate 20 s of dual-device streaming with +35 ppm and -20 ppm drift,
    # 5-20 ms random BLE delivery delay + 2% 45 ms outliers, and u32 wrap on IMU.
    base_host_ns = 10_000_000_000_000
    imu_start_raw_us = (1 << 32) - 5_000_000  # wraps 5 s into the run
    semg_start_raw_ms = 50_000

    imu_pairs: list[tuple[int, int]] = []
    semg_pairs: list[tuple[int, int]] = []

    for frame_i in range(1000):  # ~19 s at 19 ms/frame
        true_s = frame_i * 0.019
        true_host_ns = base_host_ns + int(true_s * 1e9)
        jitter_ms = rng.uniform(5.0, 20.0) + (35.0 if rng.random() < 0.02 else 0.0)
        imu_raw_us = int(imu_start_raw_us + true_s * 1e6 * (1.0 + 35e-6)) & 0xFFFFFFFF
        imu_pairs.append((imu_raw_us, true_host_ns + int(jitter_ms * 1e6)))
        imu_clock.update(imu_raw_us, true_host_ns + int(jitter_ms * 1e6))

    for frame_j in range(950):  # 19 s at 20 ms/frame
        true_s = frame_j * 0.020
        true_host_ns = base_host_ns + int(true_s * 1e9)
        jitter_ms = rng.uniform(5.0, 20.0) + (35.0 if rng.random() < 0.02 else 0.0)
        semg_raw_us = (
            int(semg_start_raw_ms + true_s * 1e3 * (1.0 - 20e-6)) & 0xFFFFFFFF
        ) * 1000
        semg_pairs.append((semg_raw_us, true_host_ns + int(jitter_ms * 1e6)))
        semg_clock.update(semg_raw_us, true_host_ns + int(jitter_ms * 1e6))

    # At true_s = 15.0 s, compare mapped host times of both devices.
    imu_u = imu_start_raw_us + int(15.0 * 1e6 * (1.0 + 35e-6))
    semg_u = int(semg_start_raw_ms + 15.0 * 1e3 * (1.0 - 20e-6)) * 1000
    err_ms = abs(imu_clock.to_host_ns(imu_u) - semg_clock.to_host_ns(semg_u)) / 1e6
    assert err_ms < 2.0
    assert imu_clock.drift_ppm is not None
    assert abs(imu_clock.drift_ppm - (-35.0)) < 10.0


def test_framed_imu_simulator_collection_and_timing(tmp_path: Path) -> None:
    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            sample_rate_hz=1000.0,
            batch_size=19,
            mtu_size=247,
            interval_s=0.015,
        ) as imu_srv, SimulatedSemgProGattServer(interval_s=0.02) as semg_srv:
            summary = await collect_dual_from_clients(
                imu_srv,
                semg_srv,
                output_dir=tmp_path,
                imu_service_uuid=DEFAULT_SERVICE_UUID,
                imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
                semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
                imu_device_name=imu_srv.name,
                imu_device_address=imu_srv.address,
                semg_device_name=semg_srv.name,
                semg_device_address=semg_srv.address,
                duration_s=0.2,
                simulated=True,
            )

        assert summary.imu_contract_version == IMU_CONTRACT_VERSION
        assert summary.imu_usable_payload_bytes == 244
        assert summary.packets_received >= 5 * 19
        assert summary.malformed_packets_dropped == 0
        assert summary.imu_frames_lost == 0
        assert summary.imu_samples_skipped == 0
        assert summary.imu_samples_lost_in_frames == 0
        assert summary.imu_measured_hz is not None
        assert abs(summary.imu_measured_hz - 1000.0) < 5.0

        with summary.csv_path.open("r", encoding="utf-8", newline="") as f:
            live_imu_rows = list(csv.DictReader(f))
        assert len(live_imu_rows) == summary.packets_received
        assert live_imu_rows[0]["frame_ctr"] == "0"
        assert live_imu_rows[0]["sample_index"] == "0"
        assert int(live_imu_rows[1]["device_time_us"]) - int(live_imu_rows[0]["device_time_us"]) == 1000
        assert int(live_imu_rows[0]["host_time_est_ns"]) > 0

    asyncio.run(_run())


def test_1khz_simulator_detects_ble_frame_loss_and_board_skips(tmp_path: Path) -> None:
    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            sample_rate_hz=1000.0,
            batch_size=19,
            mtu_size=247,
            interval_s=0.01,
            drop_frame_every_n=4,
            skip_ticks_every_n=5,
            skip_ticks_count=3,
        ) as imu_srv, SimulatedSemgProGattServer(interval_s=0.02) as semg_srv:
            summary = await collect_dual_from_clients(
                imu_srv,
                semg_srv,
                output_dir=tmp_path,
                duration_s=0.18,
                simulated=True,
            )

        assert summary.imu_frames_lost >= 1
        assert summary.imu_samples_lost_in_frames >= 19
        assert summary.imu_samples_skipped >= 3
        meta = json.loads(summary.metadata_path.read_text(encoding="utf-8"))
        assert meta["imu_frames_lost"] == summary.imu_frames_lost
        assert meta["imu_samples_skipped"] == summary.imu_samples_skipped
        assert meta["imu_samples_lost_in_frames"] == summary.imu_samples_lost_in_frames

    asyncio.run(_run())


def test_1khz_decoder_tracks_arbitrary_hardware_rate() -> None:
    """Hardware can change ODR (e.g. 208 Hz) without changing any client setting."""
    dec = ImuStreamDecoder()
    tick_us = round(1_000_000 / 208)  # 4808 us
    host_ns = 1_000_000_000_000
    for f_i in range(25):
        first_idx = f_i * 10
        t0_us = first_idx * tick_us
        samples = tuple(synthesize_xiao_imu_sample(first_idx + j) for j in range(10))
        payload = encode_imu_frame(f_i, first_idx, t0_us, samples)
        decoded, bad, gap = dec.feed(host_ns + t0_us * 1000, payload)
        assert not bad
        assert gap is not None and not gap.has_loss
        assert len(decoded) == 10

    assert dec.measured_hz is not None
    assert abs(dec.measured_hz - 208.0) < 1.0


def test_clock_map_clamps_drift_and_ignores_slope_on_short_takes() -> None:
    # Short 3-second take with 15 ms jitter jump between bin 0 and bin 2:
    # must NOT overfit a huge fake drift slope.
    short_clock = ClockMap(wrap_us=1 << 32)
    base_ns = 1_000_000_000_000
    short_clock.update(0, base_ns + 5_000_000)
    short_clock.update(1_000_000, base_ns + 1_000_000_000 + 20_000_000)
    short_clock.update(2_000_000, base_ns + 2_000_000_000 + 25_000_000)
    assert short_clock.drift_ppm is None
    # Uses tightest observed offset (5 ms) with zero slope.
    assert short_clock.to_host_ns(2_000_000) == base_ns + 2_000_000_000 + 5_000_000

    # Long take with extreme 50,000 ppm simulated skew: slope clamped to +500 ppm.
    clamped = ClockMap(wrap_us=1 << 32, min_bins_for_slope=5, max_drift_ppm=500.0)
    for sec in range(8):
        dev_us = sec * 1_000_000
        host_ns = base_ns + sec * 1_050_000_000  # +50,000 ppm
        clamped.update(dev_us, host_ns)
    assert clamped.drift_ppm is not None
    assert abs(clamped.drift_ppm - 500.0) < 1e-6


def test_imu_decoder_snaps_to_833hz_fifo_period_on_second_frame() -> None:
    dec = ImuStreamDecoder()
    s = ImuSample(10, 20, 1000, 1, 2, 3)

    f0 = encode_imu_frame(frame_ctr=0, first_idx=0, t0_us=100_000, samples=[s] * 19)
    f1 = encode_imu_frame(
        frame_ctr=1, first_idx=19, t0_us=100_000 + 19 * 1200, samples=[s] * 19
    )

    _, bad0, _ = dec.feed(1_000_000_000, f0)
    assert bad0 == []
    samples1, bad1, gap1 = dec.feed(1_000_000_000 + 19 * 1_200_000, f1)
    assert bad1 == []
    assert gap1 is not None and not gap1.has_loss
    assert samples1[1].device_time_us - samples1[0].device_time_us == 1200
    assert dec.measured_hz is not None
    assert abs(dec.measured_hz - (1_000_000.0 / 1200.0)) < 0.01


def test_metadata_reports_effective_hz_and_imu_loss_pct(tmp_path: Path) -> None:
    from sawt_ble_collector.storage import SessionWriter

    writer = SessionWriter(
        output_root=tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        enable_semg=True,
        simulated=True,
    )
    writer.session_start_utc = "2026-12-20T22:47:35.000000Z"
    writer.session_end_utc = "2026-12-20T22:47:45.000000Z"
    writer.packets_received = 7500
    writer.imu_samples_skipped = 2500
    writer.imu_samples_lost_in_frames = 0
    writer.imu_measured_hz = 1000.0
    writer.semg_packets_received = 5000
    try:
        meta = writer.build_metadata()
    finally:
        writer.close()

    assert meta["session_duration_s"] == 10.0
    assert meta["imu_effective_hz"] == 750.0
    assert meta["imu_loss_pct"] == 25.0
    assert meta["imu_measured_hz"] == 1000.0
    assert meta["semg"]["effective_hz"] == 500.0

