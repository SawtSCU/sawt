"""Pure-Python protocol constants and decoder for the Sawt XIAO-IMU prototype.

This module intentionally has no BLE transport dependency (such as Bleak) so
that packet decoding and unit conversions can be reused and unit-tested
independently of Bluetooth hardware.
"""

from __future__ import annotations

from dataclasses import dataclass
import struct

# Prototype contract identifier until a versioned spec exists under contracts/ble/.
CONTRACT_VERSION = "xiao-imu-proto-v0"

DEFAULT_DEVICE_NAME_PREFIXES: tuple[str, ...] = ("XIAO-IMU", "Sawt")
DEFAULT_SERVICE_UUID = "19B10000-E8F2-537E-4F6C-D104768A1214"
DEFAULT_IMU_CHAR_UUID = "19B10001-E8F2-537E-4F6C-D104768A1214"

# Standard BLE Device Information Service (0x180A) Firmware Revision String (0x2A26).
# Read only if exposed by the connected peripheral; the current XIAO-IMU sketch omits it.
FIRMWARE_REVISION_CHAR_UUID = "00002A26-0000-1000-8000-00805F9B34FB"

IMU_PACKET_SIZE_BYTES = 12
IMU_STRUCT = struct.Struct("<6h")

ACCEL_MG_PER_G = 1000.0
GYRO_DECI_DPS_PER_DPS = 10.0

# ---------------------------------------------------------------------------
# Placeholder 8-channel SEMG PRO contract (UNVERIFIED)
# Real SEMG PRO BLE UUIDs, payload layout, units, and sampling rate are NOT
# yet specified under contracts/ble/. Override UUIDs in CLI/GUI when known.
# ---------------------------------------------------------------------------
SEMG_CONTRACT_VERSION = "semg-pro-placeholder-v0"
SEMG_CONTRACT_STATUS = "placeholder_unverified"
SEMG_CHANNEL_COUNT = 8
DEFAULT_SEMG_DEVICE_NAME_TOKENS: tuple[str, ...] = ("semg", "emg", "armband", "sawt")
DEFAULT_SEMG_SERVICE_UUID = "19B20000-E8F2-537E-4F6C-D104768A1214"
DEFAULT_SEMG_CHAR_UUID = "19B20001-E8F2-537E-4F6C-D104768A1214"
SEMG_PACKET_SIZE_BYTES = 16
SEMG_STRUCT = struct.Struct("<8h")


class PacketDecodeError(ValueError):
    """Raised when a received IMU BLE payload does not match the 12-byte format."""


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
