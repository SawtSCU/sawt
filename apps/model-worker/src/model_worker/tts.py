"""Text-to-speech backends. Audio is PCM s16le mono, streamed in ~100 ms chunks."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Protocol

import numpy as np


@dataclass(frozen=True)
class AudioFormat:
    encoding: str = "pcm_s16le"
    sample_rate_hz: int = 16_000
    channels: int = 1

    def to_json(self) -> dict:
        return {"encoding": self.encoding, "sampleRateHz": self.sample_rate_hz, "channels": self.channels}


class TtsSynthesizer(Protocol):
    engine: str
    audio_format: AudioFormat

    def synthesize(self, text: str) -> AsyncIterator[bytes]:
        """Yield playable PCM chunks in order. Raises on synthesis failure."""
        ...


class StubTtsSynthesizer:
    """A soft tone whose length follows the text, so clients can test streaming playback."""

    engine = "stub-tone"
    audio_format = AudioFormat()
    CHUNK_MS = 100
    MS_PER_CHAR = 60
    MIN_MS, MAX_MS = 300, 3000

    def __init__(self, first_chunk_delay_ms: int = 0):
        self._first_delay_s = first_chunk_delay_ms / 1000

    def render(self, text: str) -> bytes:
        rate = self.audio_format.sample_rate_hz
        ms = min(max(len(text) * self.MS_PER_CHAR, self.MIN_MS), self.MAX_MS)
        t = np.arange(rate * ms // 1000) / rate
        fade = np.minimum(1.0, np.minimum(t, t[-1] - t) / 0.02)  # 20 ms fade in/out, no clicks
        wave = 0.2 * np.sin(2 * np.pi * 330 * t) * fade
        return (wave * 32767).astype("<i2").tobytes()

    async def synthesize(self, text: str) -> AsyncIterator[bytes]:
        pcm = self.render(text)
        step = self.audio_format.sample_rate_hz * 2 * self.CHUNK_MS // 1000
        if self._first_delay_s:
            await asyncio.sleep(self._first_delay_s)
        for i in range(0, len(pcm), step):
            yield pcm[i : i + step]
            await asyncio.sleep(0)  # let a client disconnect cancel us between chunks
