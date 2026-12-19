"""Binary WebSocket wire protocol (`stream-v1`) for continuous word-by-word ESL streaming.

Header (12 bytes, little-endian):
  seq          uint32  monotonic chunk sequence number
  t_ms         uint32  client monotonic ms since session start
  semg_n       uint16  number of sEMG rows in this frame
  imu_n        uint16  number of IMU rows in this frame

Payload:
  semg_data    float16[semg_n, semg.channels] (row-major, LE)
  imu_data     float16[imu_n, imu.channels]   (row-major, LE)

Optional server-to-client TTS frame:
  word_id      uint32  matches the `final` word event
  chunk_seq    uint32  0, 1, 2, ... per word
  pcm_data     bytes   raw pcm_s16le mono audio
"""

from __future__ import annotations

import struct
from dataclasses import dataclass

import numpy as np
from pydantic import BaseModel, ConfigDict, ValidationError

PROTOCOL_VERSION = "stream-v1"
HEADER_STRUCT = struct.Struct("<IIHH")
TTS_HEADER_STRUCT = struct.Struct("<II")
MAX_BINARY_FRAME_BYTES = 32 * 1024


class StreamProtocolError(ValueError):
    """Raised when a handshake or binary chunk violates the stream-v1 contract."""


class _StreamDesc(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    hz: int
    channels: int
    dtype: str = "f16"


class _StartMessage(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    type: str
    protocol: str = PROTOCOL_VERSION
    semg: _StreamDesc
    imu: _StreamDesc
    tts: bool = False


@dataclass(frozen=True)
class StreamSpec:
    semg_hz: int
    semg_channels: int
    imu_hz: int
    imu_channels: int
    tts: bool = False


@dataclass(frozen=True)
class SensorChunk:
    seq: int
    t_ms: int
    semg: np.ndarray  # float32 (semg_n, semg_channels)
    imu: np.ndarray   # float32 (imu_n, imu_channels)


def parse_start_message(text: str) -> StreamSpec:
    try:
        msg = _StartMessage.model_validate_json(text)
    except ValidationError as e:
        where = sorted({".".join(str(p) for p in err["loc"]) or "body" for err in e.errors()})
        raise StreamProtocolError(f"invalid start message: {', '.join(where)}") from None
    if msg.type != "start":
        raise StreamProtocolError("first message must have type='start'")
    if msg.protocol != PROTOCOL_VERSION:
        raise StreamProtocolError(f"unsupported protocol '{msg.protocol}'; expected '{PROTOCOL_VERSION}'")
    for name, s in (("semg", msg.semg), ("imu", msg.imu)):
        if s.hz <= 0 or s.channels <= 0:
            raise StreamProtocolError(f"{name}: hz and channels must be positive")
        if s.dtype != "f16":
            raise StreamProtocolError(f"{name}: only dtype='f16' is supported")
    return StreamSpec(
        semg_hz=msg.semg.hz,
        semg_channels=msg.semg.channels,
        imu_hz=msg.imu.hz,
        imu_channels=msg.imu.channels,
        tts=msg.tts,
    )


def parse_binary_chunk(data: bytes, spec: StreamSpec) -> SensorChunk:
    if len(data) > MAX_BINARY_FRAME_BYTES:
        raise StreamProtocolError(f"frame exceeds {MAX_BINARY_FRAME_BYTES} bytes")
    if len(data) < HEADER_STRUCT.size:
        raise StreamProtocolError("frame shorter than 12-byte header")

    seq, t_ms, semg_n, imu_n = HEADER_STRUCT.unpack_from(data, 0)
    semg_bytes = semg_n * spec.semg_channels * 2
    imu_bytes = imu_n * spec.imu_channels * 2
    expected = HEADER_STRUCT.size + semg_bytes + imu_bytes
    if len(data) != expected:
        raise StreamProtocolError(f"invalid frame length: expected {expected} bytes, got {len(data)}")

    offset = HEADER_STRUCT.size
    if semg_n:
        semg = np.frombuffer(data, dtype="<f2", count=semg_n * spec.semg_channels, offset=offset)
        semg = semg.reshape(semg_n, spec.semg_channels).astype(np.float32)
    else:
        semg = np.empty((0, spec.semg_channels), dtype=np.float32)
    offset += semg_bytes

    if imu_n:
        imu = np.frombuffer(data, dtype="<f2", count=imu_n * spec.imu_channels, offset=offset)
        imu = imu.reshape(imu_n, spec.imu_channels).astype(np.float32)
    else:
        imu = np.empty((0, spec.imu_channels), dtype=np.float32)

    if not (np.isfinite(semg).all() and np.isfinite(imu).all()):
        raise StreamProtocolError("chunk contains NaN or infinity")

    return SensorChunk(seq=seq, t_ms=t_ms, semg=semg, imu=imu)


def encode_binary_chunk(seq: int, t_ms: int, semg: np.ndarray, imu: np.ndarray) -> bytes:
    """Encode float32/float64 arrays into a stream-v1 binary frame (used by tests & replay)."""
    s16 = np.ascontiguousarray(semg, dtype="<f2")
    i16 = np.ascontiguousarray(imu, dtype="<f2")
    header = HEADER_STRUCT.pack(seq, t_ms, s16.shape[0], i16.shape[0])
    return header + s16.tobytes() + i16.tobytes()


def encode_tts_frame(word_id: int, chunk_seq: int, pcm: bytes) -> bytes:
    return TTS_HEADER_STRUCT.pack(word_id, chunk_seq) + pcm
