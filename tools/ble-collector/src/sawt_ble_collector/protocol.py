"""Pure-Python protocol constants and decoder for the Sawt XIAO-IMU prototype.

This module intentionally has no BLE transport dependency (such as Bleak) so
that packet decoding and unit conversions can be reused and unit-tested
independently of Bluetooth hardware.
"""

from __future__ import annotations

from dataclasses import dataclass
import struct
from typing import Literal

# Contract identifier for the framed XIAO-IMU BLE protocol (contracts/ble/xiao-imu-1khz-v1.md).
IMU_CONTRACT_VERSION = "xiao-imu-v1"

DEFAULT_DEVICE_NAME_PREFIXES: tuple[str, ...] = ("XIAO-IMU", "Sawt")
DEFAULT_SERVICE_UUID = "19B10000-E8F2-537E-4F6C-D104768A1214"
DEFAULT_IMU_CHAR_UUID = "19B10002-E8F2-537E-4F6C-D104768A1214"

# Batched IMU frame header (little-endian, 12 bytes):
#   [0]    u8   magic     (always 0xA5)
#   [1]    u8   N         (samples in frame: 1..19; 0 = MTU probe frame)
#   [2:4]  u16  frame_ctr (increments per frame, wraps at 65536)
#   [4:8]  u32  first_idx (sample index of sample 0, ticks since subscribe)
#   [8:12] u32  t0_us     (board micros() at sample 0, wraps every ~71.6 min)
IMU_FRAME_MAGIC = 0xA5
IMU_FRAME_HEADER_SIZE_BYTES = 12
IMU_FRAME_HEADER_STRUCT = struct.Struct("<BBHII")
IMU_DEFAULT_TICK_US = 1000
IMU_MIN_RECOMMENDED_BATCH = 14

# Standard BLE Device Information Service (0x180A) Firmware Revision String (0x2A26).
# Read only if exposed by the connected peripheral; the current XIAO-IMU sketch omits it.
FIRMWARE_REVISION_CHAR_UUID = "00002A26-0000-1000-8000-00805F9B34FB"

IMU_PACKET_SIZE_BYTES = 12
IMU_STRUCT = struct.Struct("<6h")

ACCEL_MG_PER_G = 1000.0
GYRO_DECI_DPS_PER_DPS = 10.0

# ---------------------------------------------------------------------------
# SEMG PRO BT-11(BLE) contract (Pages 9-10 HEX protocol + LightBlue capture)
# Service: 0xFFE0, Characteristic (TX&RX): 0xFFE2 (Write, Notify)
# ---------------------------------------------------------------------------
SEMG_CONTRACT_VERSION = "semg-pro-bt11-v1"
SEMG_CONTRACT_STATUS = "documented_hex_protocol"
SEMG_CHANNEL_COUNT = 8
DEFAULT_SEMG_DEVICE_NAME_TOKENS: tuple[str, ...] = (
    "bt-11",
    "semg",
    "emg",
    "armband",
    "sawt",
)
DEFAULT_SEMG_SERVICE_UUID = "0000FFE0-0000-1000-8000-00805F9B34FB"
DEFAULT_SEMG_CHAR_UUID = "0000FFE2-0000-1000-8000-00805F9B34FB"
SEMG_PACKET_SIZE_BYTES = 16
SEMG_STRUCT = struct.Struct("<8h")

SEMG_BT11_FRAME_SIZE_BYTES = 98
SEMG_BT11_HEADER = b"\xaa\xaa"
SEMG_BT11_PAYLOAD_LENGTH = 0x5F  # 95 bytes (Timestamp..End frame)
SEMG_BT11_END_FRAME = 0x55
SEMG_BT11_SAMPLES_PER_FRAME = 10
SEMG_BT11_TIMESTAMP_STRUCT = struct.Struct(">I")


class PacketDecodeError(ValueError):
    """Raised when a received BLE payload does not match the expected wire format."""


@dataclass(frozen=True, slots=True)
class BadPacketRecord:
    """Diagnostic record for a malformed or discarded BLE payload chunk."""

    device: Literal["imu", "semg"]
    host_receive_utc: str
    host_receive_monotonic_ns: int
    length: int
    reason: str
    raw_hex: str


@dataclass(frozen=True, slots=True)
class ImuSample:
    """Decoded 6-axis IMU sample from a single 12-byte XIAO-IMU notification.

    Raw fields preserve the exact signed 16-bit integers sent by firmware:
    - accel_*_mg: linear acceleration in milligravity (mg)
    - gyro_*_deci_dps: angular velocity in 0.1 degrees/second
    """

    accel_x_mg: int
    accel_y_mg: int
    accel_z_mg: int
    gyro_x_deci_dps: int
    gyro_y_deci_dps: int
    gyro_z_deci_dps: int

    @property
    def accel_x_g(self) -> float:
        return self.accel_x_mg / ACCEL_MG_PER_G

    @property
    def accel_y_g(self) -> float:
        return self.accel_y_mg / ACCEL_MG_PER_G

    @property
    def accel_z_g(self) -> float:
        return self.accel_z_mg / ACCEL_MG_PER_G

    @property
    def gyro_x_dps(self) -> float:
        return self.gyro_x_deci_dps / GYRO_DECI_DPS_PER_DPS

    @property
    def gyro_y_dps(self) -> float:
        return self.gyro_y_deci_dps / GYRO_DECI_DPS_PER_DPS

    @property
    def gyro_z_dps(self) -> float:
        return self.gyro_z_deci_dps / GYRO_DECI_DPS_PER_DPS


def decode_imu_packet(payload: bytes | bytearray | memoryview) -> ImuSample:
    """Decode a 12-byte little-endian XIAO-IMU payload into an ImuSample.

    Raises PacketDecodeError if payload length is not exactly 12 bytes.
    """
    view = memoryview(payload)
    if len(view) != IMU_PACKET_SIZE_BYTES:
        raise PacketDecodeError(
            f"Expected {IMU_PACKET_SIZE_BYTES}-byte IMU payload, received {len(view)} bytes"
        )
    ax, ay, az, gx, gy, gz = IMU_STRUCT.unpack(view)
    return ImuSample(
        accel_x_mg=ax,
        accel_y_mg=ay,
        accel_z_mg=az,
        gyro_x_deci_dps=gx,
        gyro_y_deci_dps=gy,
        gyro_z_deci_dps=gz,
    )


def decode_imu_packets(payload: bytes | bytearray | memoryview) -> list[ImuSample]:
    """Decode one or more packed 12-byte little-endian XIAO-IMU samples.

    Accepts any non-empty payload whose byte length is a multiple of 12 bytes
    (12 * N) so firmware batching multiple samples per BLE notification is
    absorbed without dropping data.
    """
    view = memoryview(payload)
    nbytes = len(view)
    if nbytes == 0 or nbytes % IMU_PACKET_SIZE_BYTES != 0:
        raise PacketDecodeError(
            f"Expected a non-empty multiple of {IMU_PACKET_SIZE_BYTES}-byte IMU payload, "
            f"received {nbytes} bytes"
        )
    return [
        ImuSample(
            accel_x_mg=ax,
            accel_y_mg=ay,
            accel_z_mg=az,
            gyro_x_deci_dps=gx,
            gyro_y_deci_dps=gy,
            gyro_z_deci_dps=gz,
        )
        for ax, ay, az, gx, gy, gz in IMU_STRUCT.iter_unpack(view)
    ]


def encode_imu_packet(sample: ImuSample) -> bytes:
    """Encode an ImuSample into the 12-byte little-endian XIAO-IMU wire format.

    Raises struct.error if any field falls outside signed 16-bit integer bounds.
    """
    return IMU_STRUCT.pack(
        sample.accel_x_mg,
        sample.accel_y_mg,
        sample.accel_z_mg,
        sample.gyro_x_deci_dps,
        sample.gyro_y_deci_dps,
        sample.gyro_z_deci_dps,
    )


@dataclass(frozen=True, slots=True)
class ImuFrame:
    """Decoded XIAO-IMU batched notification frame.

    When ``n_samples == 0``, the frame is an on-subscribe MTU probe whose
    ``raw_length`` reports the link's usable payload (``MTU - 3``) and
    ``samples`` is empty.
    """

    n_samples: int
    frame_ctr: int
    first_idx: int
    t0_us: int
    samples: tuple[ImuSample, ...]
    raw_length: int

    @property
    def is_probe(self) -> bool:
        return self.n_samples == 0


def decode_imu_frame(payload: bytes | bytearray | memoryview) -> ImuFrame:
    """Decode and validate a framed XIAO-IMU payload (12-byte header + 12*N samples).

    Probe frames (``magic == 0xA5`` and ``N == 0``) are returned with
    ``samples == ()`` and ``raw_length == len(payload)`` rather than raising.
    """
    view = memoryview(payload)
    nbytes = len(view)
    if nbytes < IMU_FRAME_HEADER_SIZE_BYTES:
        raise PacketDecodeError(
            f"Expected >= {IMU_FRAME_HEADER_SIZE_BYTES}-byte IMU frame, "
            f"received {nbytes} bytes"
        )
    magic, n_samples, frame_ctr, first_idx, t0_us = IMU_FRAME_HEADER_STRUCT.unpack_from(
        view, 0
    )
    if magic != IMU_FRAME_MAGIC:
        raise PacketDecodeError(
            f"Invalid IMU frame magic: expected 0x{IMU_FRAME_MAGIC:02x}, "
            f"got 0x{magic:02x}"
        )
    if n_samples == 0:
        return ImuFrame(
            n_samples=0,
            frame_ctr=frame_ctr,
            first_idx=first_idx,
            t0_us=t0_us,
            samples=(),
            raw_length=nbytes,
        )

    expected_len = IMU_FRAME_HEADER_SIZE_BYTES + IMU_PACKET_SIZE_BYTES * n_samples
    if nbytes != expected_len:
        raise PacketDecodeError(
            f"IMU frame length mismatch for N={n_samples}: "
            f"expected {expected_len} bytes, received {nbytes} bytes"
        )

    samples = tuple(
        ImuSample(
            accel_x_mg=ax,
            accel_y_mg=ay,
            accel_z_mg=az,
            gyro_x_deci_dps=gx,
            gyro_y_deci_dps=gy,
            gyro_z_deci_dps=gz,
        )
        for ax, ay, az, gx, gy, gz in IMU_STRUCT.iter_unpack(
            view[IMU_FRAME_HEADER_SIZE_BYTES:]
        )
    )
    return ImuFrame(
        n_samples=n_samples,
        frame_ctr=frame_ctr,
        first_idx=first_idx,
        t0_us=t0_us,
        samples=samples,
        raw_length=nbytes,
    )


def encode_imu_frame(
    frame_ctr: int,
    first_idx: int,
    t0_us: int,
    samples: tuple[ImuSample, ...] | list[ImuSample],
    *,
    probe_length: int | None = None,
) -> bytes:
    """Encode a batched XIAO-IMU frame (or N=0 probe frame when samples is empty)."""
    n_samples = len(samples)
    if n_samples > 255:
        raise ValueError(f"Too many samples in one IMU frame: {n_samples}")
    if n_samples == 0:
        total = max(IMU_FRAME_HEADER_SIZE_BYTES, probe_length or IMU_FRAME_HEADER_SIZE_BYTES)
        buf = bytearray(total)
        IMU_FRAME_HEADER_STRUCT.pack_into(
            buf,
            0,
            IMU_FRAME_MAGIC,
            0,
            frame_ctr & 0xFFFF,
            first_idx & 0xFFFFFFFF,
            t0_us & 0xFFFFFFFF,
        )
        return bytes(buf)

    buf = bytearray(IMU_FRAME_HEADER_SIZE_BYTES + IMU_PACKET_SIZE_BYTES * n_samples)
    IMU_FRAME_HEADER_STRUCT.pack_into(
        buf,
        0,
        IMU_FRAME_MAGIC,
        n_samples,
        frame_ctr & 0xFFFF,
        first_idx & 0xFFFFFFFF,
        t0_us & 0xFFFFFFFF,
    )
    offset = IMU_FRAME_HEADER_SIZE_BYTES
    for sample in samples:
        IMU_STRUCT.pack_into(
            buf,
            offset,
            sample.accel_x_mg,
            sample.accel_y_mg,
            sample.accel_z_mg,
            sample.gyro_x_deci_dps,
            sample.gyro_y_deci_dps,
            sample.gyro_z_deci_dps,
        )
        offset += IMU_PACKET_SIZE_BYTES
    return bytes(buf)


@dataclass(frozen=True, slots=True)
class SemgSample:
    """Decoded 8-channel sEMG sample (placeholder signed int16 raw counts)."""

    channels: tuple[int, int, int, int, int, int, int, int]


def decode_semg_packet(payload: bytes | bytearray | memoryview) -> SemgSample:
    """Decode a 16-byte little-endian placeholder 8-channel sEMG payload.

    Raises PacketDecodeError if payload length is not exactly 16 bytes.
    """
    view = memoryview(payload)
    if len(view) != SEMG_PACKET_SIZE_BYTES:
        raise PacketDecodeError(
            f"Expected {SEMG_PACKET_SIZE_BYTES}-byte sEMG payload, received {len(view)} bytes"
        )
    unpacked = SEMG_STRUCT.unpack(view)
    return SemgSample(channels=unpacked)  # type: ignore[arg-type]


def encode_semg_packet(sample: SemgSample) -> bytes:
    """Encode an 8-channel SemgSample into 16-byte little-endian wire format."""
    if len(sample.channels) != SEMG_CHANNEL_COUNT:
        raise ValueError(f"Expected {SEMG_CHANNEL_COUNT} sEMG channels")
    return SEMG_STRUCT.pack(*sample.channels)


@dataclass(frozen=True, slots=True)
class SemgBt11Frame:
    """Decoded 98-byte BT-11(BLE) FFE2 notification frame.

    Packet structure (Pages 9-10 HEX protocol):
      [0:2]   Header (AA AA)                  2 bytes
      [2]     Length (0x5F = 95)              1 byte
      [3:7]   Timestamp (big-endian uint32)   4 bytes (ms, +20 ms/frame at 500 Hz)
      [7:10]  Accelerometer (XYZ, uint8)      3 bytes
      [10:13] Gyroscope (XYZ, uint8)          3 bytes
      [13:16] Angles (Pitch, Roll, Yaw, u8)   3 bytes
      [16:96] EMG1-EMG10 (10 x 8 uint8)      80 bytes (offset-binary 0..255)
      [96]    Battery level (uint8)           1 byte
      [97]    End frame (0x55)                1 byte
    """

    length: int
    timestamp_ms: int
    accel_xyz: tuple[int, int, int]
    gyro_xyz: tuple[int, int, int]
    angles_pry: tuple[int, int, int]
    samples: tuple[SemgSample, ...]
    battery_level: int


def decode_semg_bt11_frame(
    payload: bytes | bytearray | memoryview,
) -> SemgBt11Frame:
    """Decode and validate a 98-byte BT-11(BLE) FFE2 notification frame."""
    view = memoryview(payload)
    if len(view) != SEMG_BT11_FRAME_SIZE_BYTES:
        raise PacketDecodeError(
            f"Expected {SEMG_BT11_FRAME_SIZE_BYTES}-byte BT-11 sEMG frame, received {len(view)} bytes"
        )
    raw = bytes(view)
    if raw[:2] != SEMG_BT11_HEADER:
        raise PacketDecodeError(
            f"Invalid BT-11 sEMG header: expected {SEMG_BT11_HEADER.hex(' ')}, got {raw[:2].hex(' ')}"
        )
    length = raw[2]
    if length != SEMG_BT11_PAYLOAD_LENGTH:
        raise PacketDecodeError(
            f"Invalid BT-11 sEMG length byte: expected 0x{SEMG_BT11_PAYLOAD_LENGTH:02x}, got 0x{length:02x}"
        )
    if raw[97] != SEMG_BT11_END_FRAME:
        raise PacketDecodeError(
            f"Invalid BT-11 sEMG end frame: expected 0x{SEMG_BT11_END_FRAME:02x}, got 0x{raw[97]:02x}"
        )

    (timestamp_ms,) = SEMG_BT11_TIMESTAMP_STRUCT.unpack_from(raw, 3)
    accel_xyz = (raw[7], raw[8], raw[9])
    gyro_xyz = (raw[10], raw[11], raw[12])
    angles_pry = (raw[13], raw[14], raw[15])
    samples: list[SemgSample] = []
    for i in range(SEMG_BT11_SAMPLES_PER_FRAME):
        offset = 16 + i * SEMG_CHANNEL_COUNT
        ch = tuple(raw[offset : offset + SEMG_CHANNEL_COUNT])
        samples.append(SemgSample(channels=ch))  # type: ignore[arg-type]

    return SemgBt11Frame(
        length=length,
        timestamp_ms=timestamp_ms,
        accel_xyz=accel_xyz,
        gyro_xyz=gyro_xyz,
        angles_pry=angles_pry,
        samples=tuple(samples),
        battery_level=raw[96],
    )


def encode_semg_bt11_frame(frame: SemgBt11Frame) -> bytes:
    """Encode a SemgBt11Frame into the 98-byte BT-11(BLE) wire format."""
    if len(frame.samples) != SEMG_BT11_SAMPLES_PER_FRAME:
        raise ValueError(
            f"Expected {SEMG_BT11_SAMPLES_PER_FRAME} EMG sample groups, got {len(frame.samples)}"
        )
    buf = bytearray(SEMG_BT11_FRAME_SIZE_BYTES)
    buf[0:2] = SEMG_BT11_HEADER
    buf[2] = frame.length & 0xFF
    SEMG_BT11_TIMESTAMP_STRUCT.pack_into(buf, 3, frame.timestamp_ms)
    buf[7:10] = bytes(frame.accel_xyz)
    buf[10:13] = bytes(frame.gyro_xyz)
    buf[13:16] = bytes(frame.angles_pry)
    for i, sample in enumerate(frame.samples):
        if len(sample.channels) != SEMG_CHANNEL_COUNT:
            raise ValueError(f"Expected {SEMG_CHANNEL_COUNT} sEMG channels")
        offset = 16 + i * SEMG_CHANNEL_COUNT
        buf[offset : offset + SEMG_CHANNEL_COUNT] = bytes(sample.channels)
    buf[96] = frame.battery_level & 0xFF
    buf[97] = SEMG_BT11_END_FRAME
    return bytes(buf)


def decode_semg_payload(payload: bytes | bytearray | memoryview) -> list[SemgSample]:
    """Decode either a 98-byte BT-11(BLE) frame (10 samples) or a 16-byte <8h packet."""
    view = memoryview(payload)
    if len(view) == SEMG_BT11_FRAME_SIZE_BYTES:
        return list(decode_semg_bt11_frame(view).samples)
    if len(view) == SEMG_PACKET_SIZE_BYTES:
        return [decode_semg_packet(view)]
    raise PacketDecodeError(
        f"Expected {SEMG_BT11_FRAME_SIZE_BYTES}-byte BT-11 frame or "
        f"{SEMG_PACKET_SIZE_BYTES}-byte sEMG payload, received {len(view)} bytes"
    )


class SemgBt11StreamReassembler:
    """Rolling byte-stream reassembler for 98-byte BT-11(BLE) HEX frames.

    Handles BLE ATT MTU fragmentation (e.g. 20-byte chunks) and coalesced
    back-to-back frames by syncing on ``AA AA``, verifying ``Length == 0x5F``
    and ``End == 0x55``, and reporting any discarded/corrupted byte runs.
    """

    def __init__(self, *, max_buffer_bytes: int = SEMG_BT11_FRAME_SIZE_BYTES * 8) -> None:
        if max_buffer_bytes < SEMG_BT11_FRAME_SIZE_BYTES:
            raise ValueError(
                f"max_buffer_bytes must be >= {SEMG_BT11_FRAME_SIZE_BYTES}"
            )
        self._buf = bytearray()
        self._max_buffer_bytes = max_buffer_bytes

    @property
    def pending_bytes(self) -> int:
        return len(self._buf)

    def feed(
        self, chunk: bytes | bytearray | memoryview
    ) -> tuple[list[SemgBt11Frame], list[tuple[str, bytes]]]:
        """Append ``chunk`` and return ``(decoded_frames, bad_chunks)``."""
        if chunk:
            self._buf.extend(chunk)

        frames: list[SemgBt11Frame] = []
        bad: list[tuple[str, bytes]] = []

        while len(self._buf) >= 2:
            idx = self._buf.find(SEMG_BT11_HEADER)
            if idx == -1:
                # Preserve a single trailing 0xAA in case the AA AA header
                # is split across two consecutive BLE notifications.
                keep = 1 if self._buf[-1] == SEMG_BT11_HEADER[0] else 0
                discard_len = len(self._buf) - keep
                if discard_len > 0:
                    bad.append(
                        (
                            "Discarded bytes without BT-11 header (AA AA)",
                            bytes(self._buf[:discard_len]),
                        )
                    )
                    del self._buf[:discard_len]
                break

            if idx > 0:
                bad.append(
                    (
                        "Discarded leading bytes before BT-11 header (AA AA)",
                        bytes(self._buf[:idx]),
                    )
                )
                del self._buf[:idx]

            if len(self._buf) < SEMG_BT11_FRAME_SIZE_BYTES:
                break

            candidate = bytes(self._buf[:SEMG_BT11_FRAME_SIZE_BYTES])
            try:
                frame = decode_semg_bt11_frame(candidate)
            except PacketDecodeError as exc:
                next_hdr = self._buf.find(SEMG_BT11_HEADER, 2)
                if next_hdr != -1 and next_hdr <= SEMG_BT11_FRAME_SIZE_BYTES:
                    bad.append((str(exc), bytes(self._buf[:next_hdr])))
                    del self._buf[:next_hdr]
                else:
                    bad.append((str(exc), candidate))
                    del self._buf[:SEMG_BT11_FRAME_SIZE_BYTES]
                continue

            frames.append(frame)
            del self._buf[:SEMG_BT11_FRAME_SIZE_BYTES]

        if len(self._buf) > self._max_buffer_bytes:
            overflow = len(self._buf) - self._max_buffer_bytes
            bad.append(
                (
                    "BT-11 reassembler buffer overflow",
                    bytes(self._buf[:overflow]),
                )
            )
            del self._buf[:overflow]

        return frames, bad

    def flush(self) -> list[tuple[str, bytes]]:
        """Flush any trailing incomplete fragment at session end."""
        if not self._buf:
            return []
        trailing = bytes(self._buf)
        self._buf.clear()
        return [
            (
                f"Incomplete trailing BT-11 fragment ({len(trailing)} bytes) at end of stream",
                trailing,
            )
        ]
