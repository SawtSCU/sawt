"""Stream decoders for framed XIAO-IMU and BT-11 sEMG BLE notifications.

Decoders encapsulate wire framing, probe handling, loss tracking, and
device-to-host clock alignment so BLE transport and storage stay decoupled.
"""

from __future__ import annotations

from dataclasses import dataclass
import logging
from typing import Literal

from sawt_ble_collector.protocol import (
    IMU_CONTRACT_VERSION,
    IMU_DEFAULT_TICK_US,
    IMU_FRAME_HEADER_SIZE_BYTES,
    IMU_MIN_RECOMMENDED_BATCH,
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
    PacketDecodeError,
    SEMG_BT11_SAMPLES_PER_FRAME,
    SEMG_PACKET_SIZE_BYTES,
    SemgBt11Frame,
    SemgBt11StreamReassembler,
    SemgSample,
    decode_imu_frame,
    decode_semg_packet,
)
from sawt_ble_collector.timing import ClockMap, GapEvent, GapTracker

logger = logging.getLogger(__name__)

SEMG_SAMPLE_PERIOD_US = 2000  # 500 Hz -> 2000 us per sample


@dataclass(frozen=True, slots=True)
class DecodedImuSample:
    """One decoded IMU sample with timing and loss-audit metadata."""

    sample: ImuSample
    host_receive_monotonic_ns: int
    frame_ctr: int | None = None
    sample_index: int | None = None
    device_time_us: int | None = None
    host_time_est_ns: int | None = None


@dataclass(frozen=True, slots=True)
class DecodedSemgFrame:
    """One decoded BT-11 sEMG frame with per-sample mapped host timestamps."""

    frame: SemgBt11Frame
    host_receive_monotonic_ns: int
    sample_host_times_est_ns: tuple[int, ...]


class ImuStreamDecoder:
    """Stateful, rate-agnostic decoder for framed XIAO-IMU BLE notifications.

    - Ignores ``N == 0`` probe frames and records ``usable_payload_bytes``.
    - Tracks BLE frame loss vs. board-skipped ticks via :class:`GapTracker`.
    - Maps device timestamps to host monotonic nanoseconds via :class:`ClockMap`.
    - Measures effective sample rate from ``(first_idx, t0_us)`` so hardware
      rate or batch-size changes require no client updates.
    """

    contract_version: str = IMU_CONTRACT_VERSION

    def __init__(
        self,
        *,
        nominal_tick_us: int = IMU_DEFAULT_TICK_US,
        clock_map: ClockMap | None = None,
    ) -> None:
        self._nominal_tick_us = nominal_tick_us
        self.gap_tracker = GapTracker()
        self.clock_map = clock_map if clock_map is not None else ClockMap(wrap_us=1 << 32)
        self.usable_payload_bytes: int | None = None
        self.probe_frames_seen: int = 0
        self._first_idx_seen: int | None = None
        self._first_t0_us: int | None = None
        self._last_idx_seen: int | None = None
        self._last_t0_us: int | None = None
        self._tick_us_est: float = float(nominal_tick_us)
        self._tick_us_initialized: bool = False
        self._prev_frame_idx: int | None = None
        self._prev_frame_t0_us: int | None = None

    @property
    def measured_hz(self) -> float | None:
        if (
            self._first_idx_seen is None
            or self._last_idx_seen is None
            or self._first_t0_us is None
            or self._last_t0_us is None
        ):
            return None
        d_idx = (self._last_idx_seen - self._first_idx_seen) & 0xFFFFFFFF
        dt_us = self._last_t0_us - self._first_t0_us
        if d_idx <= 0 or dt_us <= 0:
            return None
        return d_idx * 1_000_000.0 / dt_us

    def feed(
        self, host_mono_ns: int, payload: bytes, *, update_clock: bool = True
    ) -> tuple[list[DecodedImuSample], list[tuple[str, bytes]], GapEvent | None]:
        """Decode one BLE notification into samples, bad chunks, and optional gap event."""
        try:
            frame = decode_imu_frame(payload)
        except PacketDecodeError as exc:
            return [], [(str(exc), payload)], None

        if frame.is_probe:
            self.probe_frames_seen += 1
            self.usable_payload_bytes = frame.raw_length
            derived_n = (frame.raw_length - IMU_FRAME_HEADER_SIZE_BYTES) // IMU_PACKET_SIZE_BYTES
            logger.info(
                "XIAO-IMU probe frame: usable_payload=%d B (derived N=%d)",
                frame.raw_length,
                derived_n,
            )
            if derived_n < IMU_MIN_RECOMMENDED_BATCH:
                logger.warning(
                    "XIAO-IMU usable payload %d B gives N=%d (< %d); "
                    "frame rate may exceed the BLE link budget.",
                    frame.raw_length,
                    derived_n,
                    IMU_MIN_RECOMMENDED_BATCH,
                )
            return [], [], None

        gap = self.gap_tracker.update(frame.frame_ctr, frame.first_idx, frame.n_samples)
        if update_clock:
            unwrapped_t0 = self.clock_map.update(frame.t0_us, host_mono_ns)
        else:
            unwrapped_t0 = self.clock_map.unwrap(frame.t0_us)

        # Track actual sample period so hardware can change ODR without client changes.
        if self._prev_frame_idx is not None and self._prev_frame_t0_us is not None:
            d_idx = (frame.first_idx - self._prev_frame_idx) & 0xFFFFFFFF
            dt = unwrapped_t0 - self._prev_frame_t0_us
            if 0 < d_idx < 10_000 and dt > 0:
                inst_tick = dt / d_idx
                if 100.0 <= inst_tick <= 100_000.0:
                    if not self._tick_us_initialized:
                        self._tick_us_est = inst_tick
                        self._tick_us_initialized = True
                    else:
                        self._tick_us_est = 0.8 * self._tick_us_est + 0.2 * inst_tick
        self._prev_frame_idx = frame.first_idx
        self._prev_frame_t0_us = unwrapped_t0

        if self._first_idx_seen is None:
            self._first_idx_seen = frame.first_idx
            self._first_t0_us = unwrapped_t0
        self._last_idx_seen = frame.first_idx
        self._last_t0_us = unwrapped_t0

        tick_us = round(self._tick_us_est)
        decoded: list[DecodedImuSample] = []
        for i, sample in enumerate(frame.samples):
            dev_us = unwrapped_t0 + i * tick_us
            decoded.append(
                DecodedImuSample(
                    sample=sample,
                    host_receive_monotonic_ns=host_mono_ns,
                    frame_ctr=frame.frame_ctr,
                    sample_index=(frame.first_idx + i) & 0xFFFFFFFF,
                    device_time_us=dev_us,
                    host_time_est_ns=self.clock_map.to_host_ns(dev_us),
                )
            )
        return decoded, [], gap

    def flush(self) -> list[tuple[str, bytes]]:
        return []


class SemgBt11StreamDecoder:
    """Stateful decoder for SEMG PRO BT-11 frames with ClockMap host alignment.

    ``timestamp_anchor`` controls whether BT-11 ``timestamp_ms`` is interpreted
    as the ``"end"`` of the 10-sample frame (matching ``tools/esl-model/src/esl/data.py``)
    or the ``"start"`` of the frame.
    """

    def __init__(
        self,
        *,
        clock_map: ClockMap | None = None,
        timestamp_anchor: Literal["end", "start"] = "end",
        sample_period_us: int = SEMG_SAMPLE_PERIOD_US,
    ) -> None:
        self._reassembler = SemgBt11StreamReassembler()
        self.clock_map = (
            clock_map
            if clock_map is not None
            else ClockMap(wrap_us=(1 << 32) * 1000)
        )
        self._timestamp_anchor = timestamp_anchor
        self._sample_period_us = sample_period_us

    def feed(
        self, host_mono_ns: int, payload: bytes, *, update_clock: bool = True
    ) -> tuple[list[DecodedSemgFrame], list[SemgSample], list[tuple[str, bytes]]]:
        """Decode one BLE notification into BT-11 frames, legacy 16 B samples, and bad chunks."""
        if self._reassembler.pending_bytes == 0 and len(payload) == SEMG_PACKET_SIZE_BYTES:
            try:
                legacy_sample = decode_semg_packet(payload)
            except PacketDecodeError as exc:
                return [], [], [(str(exc), payload)]
            return [], [legacy_sample], []

        frames, bad_chunks = self._reassembler.feed(payload)
        decoded_frames: list[DecodedSemgFrame] = []
        for frame in frames:
            raw_us = frame.timestamp_ms * 1000
            if update_clock:
                unwrapped_us = self.clock_map.update(raw_us, host_mono_ns)
            else:
                unwrapped_us = self.clock_map.unwrap(raw_us)

            n = len(frame.samples) or SEMG_BT11_SAMPLES_PER_FRAME
            if self._timestamp_anchor == "end":
                times = tuple(
                    self.clock_map.to_host_ns(
                        unwrapped_us - (n - 1 - j) * self._sample_period_us
                    )
                    for j in range(n)
                )
            else:
                times = tuple(
                    self.clock_map.to_host_ns(unwrapped_us + j * self._sample_period_us)
                    for j in range(n)
                )
            decoded_frames.append(
                DecodedSemgFrame(
                    frame=frame,
                    host_receive_monotonic_ns=host_mono_ns,
                    sample_host_times_est_ns=times,
                )
            )
        return decoded_frames, [], bad_chunks

    def flush(self) -> list[tuple[str, bytes]]:
        return self._reassembler.flush()
