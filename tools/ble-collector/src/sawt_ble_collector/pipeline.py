"""Decoupled dual-stream ingest pipeline: Transport -> MonitoredQueue -> Raw -> Decoders -> Sinks."""

from __future__ import annotations

from collections.abc import Callable, Sequence
from dataclasses import dataclass
import logging
from pathlib import Path
import queue
import threading
import time
from typing import Literal, Protocol

from sawt_ble_collector.decoders import (
    DecodedImuSample,
    DecodedSemgFrame,
    ImuStreamDecoder,
    SemgBt11StreamDecoder,
)
from sawt_ble_collector.protocol import (
    BadPacketRecord,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
    SemgBt11Frame,
    SemgSample,
)
from sawt_ble_collector.storage import (
    FolderStructure,
    QualityStatus,
    SessionWriter,
    SigningLabel,
)
from sawt_ble_collector.timing import SessionClockAnchor

logger = logging.getLogger(__name__)


@dataclass(frozen=True, slots=True)
class PipelineMetrics:
    """Live observability snapshot exported from the ingest pipeline."""

    queue_depth: int
    queue_peak_depth: int
    imu_frames_received: int
    imu_frames_lost: int
    imu_samples_skipped: int
    imu_samples_lost_in_frames: int
    imu_usable_payload_bytes: int | None
    imu_measured_hz: float | None


@dataclass(frozen=True, slots=True)
class SessionConfig:
    """Configuration object for a dual-sensor recording session."""

    output_dir: Path
    imu_service_uuid: str = DEFAULT_SERVICE_UUID
    imu_char_uuid: str = DEFAULT_IMU_CHAR_UUID
    semg_service_uuid: str = DEFAULT_SEMG_SERVICE_UUID
    semg_char_uuid: str = DEFAULT_SEMG_CHAR_UUID
    duration_s: float | None = None
    simulated: bool = False
    signing_label: SigningLabel | None = None
    sample_name: str | None = None
    quality_status: QualityStatus = "valid"
    folder_structure: FolderStructure = "sentence_person_takes"
    bt11_timestamp_anchor: Literal["end", "start"] = "end"


class MonitoredQueue:
    """Lock-free ``SimpleQueue`` wrapper tracking current and peak queue depth."""

    def __init__(self) -> None:
        self._q: queue.SimpleQueue[tuple[Literal["imu", "semg"], int, bytes] | None] = (
            queue.SimpleQueue()
        )
        self.peak_depth: int = 0

    @property
    def depth(self) -> int:
        return self._q.qsize()

    def put(self, item: tuple[Literal["imu", "semg"], int, bytes] | None) -> None:
        self._q.put(item)
        size = self._q.qsize()
        if size > self.peak_depth:
            self.peak_depth = size

    def get(self) -> tuple[Literal["imu", "semg"], int, bytes] | None:
        return self._q.get()


class StreamSink(Protocol):
    """Consumer interface attached to :class:`DualStreamPipeline`."""

    def on_imu_batch(self, batch: list[DecodedImuSample], utc_ts: str) -> None: ...

    def on_semg_frame(self, dframe: DecodedSemgFrame, utc_ts: str) -> None: ...

    def on_semg_legacy_sample(
        self, sample: SemgSample, utc_ts: str, host_mono_ns: int
    ) -> None: ...

    def on_bad_packet(self, record: BadPacketRecord) -> None: ...

    def on_metrics(self, metrics: PipelineMetrics) -> None: ...


class CsvSessionSink:
    """Writes decoded IMU/sEMG samples and bad packets to :class:`SessionWriter`."""

    def __init__(self, writer: SessionWriter) -> None:
        self._writer = writer

    def on_imu_batch(self, batch: list[DecodedImuSample], utc_ts: str) -> None:
        w = self._writer
        for item in batch:
            w.write_sample(
                item.sample,
                host_receive_utc=utc_ts,
                host_receive_monotonic_ns=item.host_receive_monotonic_ns,
                frame_ctr=item.frame_ctr,
                sample_index=item.sample_index,
                device_time_us=item.device_time_us,
                host_time_est_ns=item.host_time_est_ns,
            )

    def on_semg_frame(self, dframe: DecodedSemgFrame, utc_ts: str) -> None:
        w = self._writer
        fr = dframe.frame
        for sample, est_ns in zip(fr.samples, dframe.sample_host_times_est_ns):
            w.write_semg_sample(
                sample,
                host_receive_utc=utc_ts,
                host_receive_monotonic_ns=dframe.host_receive_monotonic_ns,
                device_timestamp_ms=fr.timestamp_ms,
                accel_xyz=fr.accel_xyz,
                gyro_xyz=fr.gyro_xyz,
                angles_pry=fr.angles_pry,
                host_time_est_ns=est_ns,
            )

    def on_semg_legacy_sample(
        self, sample: SemgSample, utc_ts: str, host_mono_ns: int
    ) -> None:
        self._writer.write_semg_sample(
            sample,
            host_receive_utc=utc_ts,
            host_receive_monotonic_ns=host_mono_ns,
        )

    def on_bad_packet(self, record: BadPacketRecord) -> None:
        self._writer.record_bad_packet(record)

    def on_metrics(self, metrics: PipelineMetrics) -> None:
        _ = metrics


class CallbackSink:
    """Adapter bridging legacy per-sample/frame/error callbacks to :class:`StreamSink`."""

    def __init__(
        self,
        *,
        on_sample: Callable[[ImuSample, str, int], None] | None = None,
        on_malformed: Callable[[str], None] | None = None,
        on_semg_sample: Callable[[SemgSample, str, int], None] | None = None,
        on_semg_frame: Callable[[SemgBt11Frame, str, int], None] | None = None,
        on_semg_malformed: Callable[[str], None] | None = None,
        on_bad_packet: Callable[[BadPacketRecord], None] | None = None,
        on_metrics: Callable[[PipelineMetrics], None] | None = None,
    ) -> None:
        self._on_sample = on_sample
        self._on_malformed = on_malformed
        self._on_semg_sample = on_semg_sample
        self._on_semg_frame = on_semg_frame
        self._on_semg_malformed = on_semg_malformed
        self._on_bad_packet = on_bad_packet
        self._on_metrics = on_metrics

    def on_imu_batch(self, batch: list[DecodedImuSample], utc_ts: str) -> None:
        if self._on_sample is None:
            return
        for item in batch:
            ts_ns = (
                item.host_time_est_ns
                if item.host_time_est_ns is not None
                else item.host_receive_monotonic_ns
            )
            self._on_sample(item.sample, utc_ts, ts_ns)

    def on_semg_frame(self, dframe: DecodedSemgFrame, utc_ts: str) -> None:
        if self._on_semg_frame is not None:
            self._on_semg_frame(dframe.frame, utc_ts, dframe.host_receive_monotonic_ns)
        if self._on_semg_sample is not None and dframe.frame.samples:
            self._on_semg_sample(
                dframe.frame.samples[-1], utc_ts, dframe.host_receive_monotonic_ns
            )

    def on_semg_legacy_sample(
        self, sample: SemgSample, utc_ts: str, host_mono_ns: int
    ) -> None:
        if self._on_semg_sample is not None:
            self._on_semg_sample(sample, utc_ts, host_mono_ns)

    def on_bad_packet(self, record: BadPacketRecord) -> None:
        if self._on_bad_packet is not None:
            self._on_bad_packet(record)
        if record.device == "imu" and self._on_malformed is not None:
            self._on_malformed(record.reason)
        elif record.device == "semg" and self._on_semg_malformed is not None:
            self._on_semg_malformed(record.reason)

    def on_metrics(self, metrics: PipelineMetrics) -> None:
        if self._on_metrics is not None:
            self._on_metrics(metrics)


class DualStreamPipeline:
    """Single-worker ingest pipeline separating BLE transport from decoding and storage."""

    def __init__(
        self,
        writer: SessionWriter,
        *,
        imu_decoder: ImuStreamDecoder,
        semg_decoder: SemgBt11StreamDecoder,
        sinks: Sequence[StreamSink] = (),
    ) -> None:
        self.writer = writer
        self.imu_decoder = imu_decoder
        self.semg_decoder = semg_decoder
        self.anchor = SessionClockAnchor.capture()
        self.queue = MonitoredQueue()
        self._sinks: list[StreamSink] = [CsvSessionSink(writer), *sinks]

        self._thread = threading.Thread(
            target=self._drain, name="sawt-dual-pipeline", daemon=True
        )
        self._started = False

    def start(self) -> None:
        if not self._started:
            self._started = True
            self._thread.start()

    def enqueue(self, stream: Literal["imu", "semg"], host_mono_ns: int, payload: bytes) -> None:
        """Hot-path entry point called directly from Bleak notify callbacks (~0.15 us)."""
        self.queue.put((stream, host_mono_ns, payload))

    def snapshot_metrics(self) -> PipelineMetrics:
        gt = self.imu_decoder.gap_tracker
        return PipelineMetrics(
            queue_depth=self.queue.depth,
            queue_peak_depth=self.queue.peak_depth,
            imu_frames_received=gt.frames_received,
            imu_frames_lost=gt.frames_lost,
            imu_samples_skipped=gt.samples_skipped,
            imu_samples_lost_in_frames=gt.samples_lost_in_frames,
            imu_usable_payload_bytes=self.imu_decoder.usable_payload_bytes,
            imu_measured_hz=self.imu_decoder.measured_hz,
        )

    def _emit_bad(
        self,
        device: Literal["imu", "semg"],
        utc_ts: str,
        mono_ns: int,
        reason: str,
        bad_bytes: bytes,
    ) -> None:
        record = BadPacketRecord(
            device=device,
            host_receive_utc=utc_ts,
            host_receive_monotonic_ns=mono_ns,
            length=len(bad_bytes),
            reason=reason,
            raw_hex=bad_bytes.hex(" "),
        )
        logger.warning(
            "Dropping malformed %s packet (%d B): %s",
            device.upper(),
            len(bad_bytes),
            reason,
        )
        for sink in self._sinks:
            sink.on_bad_packet(record)

    def _drain(self) -> None:
        last_semg_mono_ns = self.anchor.start_mono_ns
        notif_count = 0
        while True:
            item = self.queue.get()
            if item is None:
                break
            device, mono_ns, raw_bytes = item
            utc_ts = self.anchor.mono_to_utc_iso(mono_ns)
            notif_count += 1

            if device == "imu":
                decoded, bad_chunks, gap = self.imu_decoder.feed(mono_ns, raw_bytes)
                for reason, bad_bytes in bad_chunks:
                    self._emit_bad("imu", utc_ts, mono_ns, reason, bad_bytes)
                if gap is not None and gap.has_loss:
                    logger.warning(
                        "XIAO-IMU loss detected: frames_lost=+%d, samples_skipped=+%d, "
                        "samples_lost_in_frames=+%d",
                        gap.frames_lost,
                        gap.samples_skipped,
                        gap.samples_lost_in_frames,
                    )
                if decoded:
                    for sink in self._sinks:
                        sink.on_imu_batch(decoded, utc_ts)
            else:
                last_semg_mono_ns = mono_ns
                frames, legacy_samples, bad_chunks = self.semg_decoder.feed(
                    mono_ns, raw_bytes
                )
                for reason, bad_bytes in bad_chunks:
                    self._emit_bad("semg", utc_ts, mono_ns, reason, bad_bytes)
                for legacy in legacy_samples:
                    for sink in self._sinks:
                        sink.on_semg_legacy_sample(legacy, utc_ts, mono_ns)
                for dframe in frames:
                    for sink in self._sinks:
                        sink.on_semg_frame(dframe, utc_ts)

            if notif_count % 20 == 0:
                metrics = self.snapshot_metrics()
                for sink in self._sinks:
                    sink.on_metrics(metrics)

        for reason, trailing_bytes in self.semg_decoder.flush():
            self._emit_bad(
                "semg",
                self.anchor.mono_to_utc_iso(last_semg_mono_ns),
                last_semg_mono_ns,
                reason,
                trailing_bytes,
            )

        # Push final metrics snapshot and persist onto SessionWriter before close.
        final_metrics = self.snapshot_metrics()
        for sink in self._sinks:
            sink.on_metrics(final_metrics)

        self.writer.imu_frames_received = final_metrics.imu_frames_received
        self.writer.imu_frames_lost = final_metrics.imu_frames_lost
        self.writer.imu_samples_skipped = final_metrics.imu_samples_skipped
        self.writer.imu_samples_lost_in_frames = final_metrics.imu_samples_lost_in_frames
        self.writer.imu_usable_payload_bytes = final_metrics.imu_usable_payload_bytes
        self.writer.imu_measured_hz = final_metrics.imu_measured_hz
        self.writer.imu_clock_drift_ppm = self.imu_decoder.clock_map.drift_ppm
        self.writer.semg_clock_drift_ppm = self.semg_decoder.clock_map.drift_ppm
        self.writer.queue_peak_depth = final_metrics.queue_peak_depth

        if self.imu_decoder.gap_tracker.has_loss:
            logger.warning(
                "SESSION LOSS WARNING: IMU frames_lost=%d, samples_skipped=%d, "
                "samples_lost_in_frames=%d",
                final_metrics.imu_frames_lost,
                final_metrics.imu_samples_skipped,
                final_metrics.imu_samples_lost_in_frames,
            )

    def stop_and_join(self) -> None:
        """Signal the writer thread to drain remaining notifications and stop."""
        self.queue.put(None)
        if self._started:
            self._thread.join()
