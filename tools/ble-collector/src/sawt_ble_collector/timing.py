"""Pure-Python clock alignment, counter unwrapping, and dual-counter gap tracking.

Matches the ``xiao-imu-1khz-v1`` contract (`contracts/ble/xiao-imu-1khz-v1.md`)
and BT-11 sEMG synchronization model using only the Python standard library.
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import time


@dataclass(frozen=True, slots=True)
class SessionClockAnchor:
    """Single (UTC, monotonic_ns) pair captured at session start.

    Derives per-notification ISO-8601 UTC strings from ``monotonic_ns`` so BLE
    notify callbacks never call ``datetime.now()`` on the hot path.
    """

    start_utc: datetime
    start_mono_ns: int

    @classmethod
    def capture(cls) -> SessionClockAnchor:
        return cls(
            start_utc=datetime.now(timezone.utc),
            start_mono_ns=time.monotonic_ns(),
        )

    def mono_to_utc_iso(self, mono_ns: int) -> str:
        delta_us = (mono_ns - self.start_mono_ns) / 1000.0
        dt = self.start_utc + timedelta(microseconds=delta_us)
        return dt.isoformat().replace("+00:00", "Z")


@dataclass(frozen=True, slots=True)
class GapEvent:
    """Per-frame loss accounting returned by :class:`GapTracker`."""

    frames_lost: int = 0
    samples_skipped: int = 0
    samples_lost_in_frames: int = 0

    @property
    def has_loss(self) -> bool:
        return (
            self.frames_lost > 0
            or self.samples_skipped > 0
            or self.samples_lost_in_frames > 0
        )


class GapTracker:
    """Tracks BLE frame loss vs. board-skipped ticks for ``xiao-imu-1khz-v1``.

    - ``frame_ctr`` (u16) jump > 1 -> frames lost on the BLE link / host.
    - ``first_idx`` (u32) jump with contiguous ``frame_ctr`` -> board skipped ticks.
    - ``first_idx`` jump with ``frame_ctr`` jump -> samples inside the lost frame(s).
    """

    def __init__(self) -> None:
        self._last_frame_ctr: int | None = None
        self._expected_next_idx: int | None = None
        self.frames_received: int = 0
        self.samples_received: int = 0
        self.frames_lost: int = 0
        self.samples_skipped: int = 0
        self.samples_lost_in_frames: int = 0

    @property
    def has_loss(self) -> bool:
        return (
            self.frames_lost > 0
            or self.samples_skipped > 0
            or self.samples_lost_in_frames > 0
        )

    @property
    def total_samples_missing(self) -> int:
        return self.samples_skipped + self.samples_lost_in_frames

    def update(self, frame_ctr: int, first_idx: int, n_samples: int) -> GapEvent:
        """Record one data frame (``n_samples >= 1``) and return any detected gap."""
        self.frames_received += 1
        self.samples_received += n_samples

        if self._last_frame_ctr is None or self._expected_next_idx is None:
            self._last_frame_ctr = frame_ctr & 0xFFFF
            self._expected_next_idx = (first_idx + n_samples) & 0xFFFFFFFF
            return GapEvent()

        d_frame = (frame_ctr - self._last_frame_ctr) & 0xFFFF
        d_idx = (first_idx - self._expected_next_idx) & 0xFFFFFFFF

        frames_lost = 0
        samples_skipped = 0
        samples_lost_in_frames = 0

        if d_frame == 0:
            # Duplicate frame counter; treat as out-of-order/duplicate without crashing.
            pass
        elif d_frame > 1:
            frames_lost = d_frame - 1
            self.frames_lost += frames_lost
            if d_idx > 0:
                samples_lost_in_frames = d_idx
                self.samples_lost_in_frames += samples_lost_in_frames
        else:
            # Contiguous frame_ctr (d_frame == 1): any index jump is board-skipped ticks.
            if d_idx > 0:
                samples_skipped = d_idx
                self.samples_skipped += samples_skipped

        self._last_frame_ctr = frame_ctr & 0xFFFF
        self._expected_next_idx = (first_idx + n_samples) & 0xFFFFFFFF
        return GapEvent(
            frames_lost=frames_lost,
            samples_skipped=samples_skipped,
            samples_lost_in_frames=samples_lost_in_frames,
        )


class ClockMap:
    """Maps a wrapping device microsecond clock onto the host monotonic clock.

    In each 1-second bin of device time, records the minimum
    ``(host_ns - dev_us * 1000)`` offset (since BLE delivery delay is never
    negative) and fits an ordinary-least-squares line through the bin minima to
    track both clock offset and crystal drift (ppm).
    """

    def __init__(
        self,
        *,
        wrap_us: int = 1 << 32,
        bin_us: int = 1_000_000,
        min_bins_for_slope: int = 5,
        max_drift_ppm: float = 500.0,
    ) -> None:
        if wrap_us <= 0:
            raise ValueError("wrap_us must be positive")
        if bin_us <= 0:
            raise ValueError("bin_us must be positive")
        if min_bins_for_slope < 2:
            raise ValueError("min_bins_for_slope must be >= 2")
        if max_drift_ppm < 0:
            raise ValueError("max_drift_ppm must be non-negative")
        self._wrap_us = wrap_us
        self._half_wrap_us = wrap_us // 2
        self._bin_us = bin_us
        self._min_bins_for_slope = min_bins_for_slope
        self._max_slope_ns_per_us = max_drift_ppm / 1000.0

        self._last_raw_us: int | None = None
        self._wrap_offset_us: int = 0
        self._first_unwrapped_us: int | None = None

        # bin_index -> (dev_us_at_min, min_offset_ns)
        self._bins: dict[int, tuple[int, int]] = {}
        self._intercept_ns: float | None = None
        self._slope_ns_per_us: float = 0.0
        self._ref_dev_us: int = 0

    @property
    def drift_ppm(self) -> float | None:
        """Estimated device-vs-host clock drift in parts-per-million, or None before fit."""
        if len(self._bins) < self._min_bins_for_slope:
            return None
        # offset_ns = host_ns - dev_us * 1000.
        # Slope is d(offset_ns)/d(dev_us) in ns/us = 1e-3 s/s -> * 1000 gives ppm.
        return self._slope_ns_per_us * 1000.0

    def unwrap(self, raw_us: int) -> int:
        """Monotonically unwrap a raw device microsecond timestamp."""
        raw = raw_us % self._wrap_us
        if self._last_raw_us is None:
            self._last_raw_us = raw
            return raw
        delta = raw - self._last_raw_us
        if delta < -self._half_wrap_us:
            self._wrap_offset_us += self._wrap_us
        elif delta > self._half_wrap_us:
            # Small backward jitter across wrap boundary
            self._wrap_offset_us -= self._wrap_us
        self._last_raw_us = raw
        return self._wrap_offset_us + raw

    def update(self, raw_us: int, host_ns: int) -> int:
        """Ingest one ``(raw_us, host_ns)`` observation and return unwrapped ``dev_us``."""
        unwrapped_us = self.unwrap(raw_us)
        if self._first_unwrapped_us is None:
            self._first_unwrapped_us = unwrapped_us
            self._ref_dev_us = unwrapped_us

        offset_ns = host_ns - unwrapped_us * 1000
        bin_idx = (unwrapped_us - self._first_unwrapped_us) // self._bin_us
        prev = self._bins.get(bin_idx)
        if prev is None or offset_ns < prev[1]:
            self._bins[bin_idx] = (unwrapped_us, offset_ns)
            self._refit()

        return unwrapped_us

    def _refit(self) -> None:
        n = len(self._bins)
        if n == 0:
            return
        if n < self._min_bins_for_slope:
            # Short recordings (< 5 s): use the tightest observed minimum offset
            # with zero slope so BLE delivery jitter cannot overfit a fake drift.
            best_dev_us, best_off_ns = min(self._bins.values(), key=lambda pair: pair[1])
            self._ref_dev_us = best_dev_us
            self._intercept_ns = float(best_off_ns)
            self._slope_ns_per_us = 0.0
            return

        xs = [float(dev_us - self._ref_dev_us) for dev_us, _ in self._bins.values()]
        ys = [float(off_ns) for _, off_ns in self._bins.values()]
        mean_x = sum(xs) / n
        mean_y = sum(ys) / n
        sxx = sum((x - mean_x) ** 2 for x in xs)
        if sxx <= 0.0:
            self._intercept_ns = mean_y
            self._slope_ns_per_us = 0.0
            return
        sxy = sum((x - mean_x) * (y - mean_y) for x, y in zip(xs, ys))
        slope = sxy / sxx
        max_slope = self._max_slope_ns_per_us
        if slope > max_slope:
            slope = max_slope
        elif slope < -max_slope:
            slope = -max_slope
        self._slope_ns_per_us = slope
        self._intercept_ns = mean_y - slope * mean_x

    def to_host_ns(self, unwrapped_dev_us: int) -> int:
        """Map an unwrapped device microsecond timestamp onto the host monotonic clock."""
        if self._intercept_ns is None:
            return unwrapped_dev_us * 1000
        dx = float(unwrapped_dev_us - self._ref_dev_us)
        offset_ns = self._intercept_ns + self._slope_ns_per_us * dx
        return int(round(unwrapped_dev_us * 1000 + offset_ns))

    def fit_offline(self, pairs: Sequence[tuple[int, int]]) -> list[int]:
        """Two-pass offline fit over ``(raw_us, host_ns)`` pairs.

        Returns the list of unwrapped device microsecond timestamps; afterwards
        :meth:`to_host_ns` uses the full-session linear fit.
        """
        return [self.update(raw_us, host_ns) for raw_us, host_ns in pairs]
