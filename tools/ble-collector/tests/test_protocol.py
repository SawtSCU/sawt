"""Focused tests for pure-Python XIAO-IMU packet decoding and unit conversions."""

from __future__ import annotations

import struct

import pytest

from sawt_ble_collector.protocol import (
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
    PacketDecodeError,
    SEMG_BT11_FRAME_SIZE_BYTES,
    SEMG_PACKET_SIZE_BYTES,
    SemgSample,
    decode_imu_packet,
    decode_semg_bt11_frame,
    decode_semg_packet,
    decode_semg_payload,
    encode_imu_packet,
    encode_semg_packet,
)


def test_decode_zero_payload() -> None:
    sample = decode_imu_packet(b"\x00" * IMU_PACKET_SIZE_BYTES)
    assert sample == ImuSample(0, 0, 0, 0, 0, 0)
    assert sample.accel_x_g == 0.0
    assert sample.accel_y_g == 0.0
    assert sample.accel_z_g == 0.0
    assert sample.gyro_x_dps == 0.0
    assert sample.gyro_y_dps == 0.0
    assert sample.gyro_z_dps == 0.0


def test_decode_little_endian_signed_values_and_unit_conversions() -> None:
    # accel: +1000 mg, -250 mg, +500 mg; gyro: -125 (0.1 dps), +10 (0.1 dps), -1 (0.1 dps)
    raw = struct.pack("<6h", 1000, -250, 500, -125, 10, -1)
    sample = decode_imu_packet(raw)

    assert sample.accel_x_mg == 1000
    assert sample.accel_y_mg == -250
    assert sample.accel_z_mg == 500
    assert sample.gyro_x_deci_dps == -125
    assert sample.gyro_y_deci_dps == 10
    assert sample.gyro_z_deci_dps == -1

    assert sample.accel_x_g == pytest.approx(1.0)
    assert sample.accel_y_g == pytest.approx(-0.25)
    assert sample.accel_z_g == pytest.approx(0.5)
    assert sample.gyro_x_dps == pytest.approx(-12.5)
    assert sample.gyro_y_dps == pytest.approx(1.0)
    assert sample.gyro_z_dps == pytest.approx(-0.1)


def test_decode_int16_min_and_max_bounds() -> None:
    raw = struct.pack("<6h", -32768, 32767, -1, 32767, -32768, 0)
    sample = decode_imu_packet(raw)

    assert sample.accel_x_mg == -32768
    assert sample.accel_y_mg == 32767
    assert sample.accel_z_mg == -1
    assert sample.gyro_x_deci_dps == 32767
    assert sample.gyro_y_deci_dps == -32768
    assert sample.gyro_z_deci_dps == 0

    assert sample.accel_x_g == pytest.approx(-32.768)
    assert sample.accel_y_g == pytest.approx(32.767)
    assert sample.gyro_x_dps == pytest.approx(3276.7)
    assert sample.gyro_y_dps == pytest.approx(-3276.8)


def test_decode_accepts_bytes_bytearray_and_memoryview() -> None:
    expected = ImuSample(12, -34, 998, 45, -67, 89)
    raw = encode_imu_packet(expected)

    assert decode_imu_packet(raw) == expected
    assert decode_imu_packet(bytearray(raw)) == expected
    assert decode_imu_packet(memoryview(raw)) == expected


@pytest.mark.parametrize("length", [0, 1, 6, 11, 13, 20])
def test_decode_rejects_wrong_packet_lengths(length: int) -> None:
    payload = bytes(range(length))
    with pytest.raises(PacketDecodeError, match=f"received {length} bytes"):
        decode_imu_packet(payload)


def test_decode_semg_packet_signed_8_channels() -> None:
    expected = SemgSample(channels=(-32768, -500, -1, 0, 1, 250, 1500, 32767))
    raw = encode_semg_packet(expected)
    assert len(raw) == SEMG_PACKET_SIZE_BYTES
    assert decode_semg_packet(raw) == expected
    assert decode_semg_packet(bytearray(raw)) == expected


@pytest.mark.parametrize("length", [0, 8, 15, 17, 24])
def test_decode_semg_rejects_wrong_packet_lengths(length: int) -> None:
    with pytest.raises(PacketDecodeError, match=f"received {length} bytes"):
        decode_semg_packet(bytes(length))


def test_decode_bt11_98_byte_frame_from_captured_hex() -> None:
    # Exact 98-byte FFE2 notification captured in LightBlue at 00:55:26.108
    raw = bytes.fromhex(
        "AAAA5F000255B8016F797F7F7FCD470A"
        "78797D797D797B79"
        "77787D797D7C7C79"
        "77777D787D7F7E79"
        "76767D787E817F79"
        "76767C787E848179"
        "76757C787E86827A"
        "7C7E7E7C7D6E767A"
        "7B7D7E7B7D707779"
        "7A7C7E7A7D737879"
        "797A7D7A7D767A79"
        "5255"
    )
    assert len(raw) == SEMG_BT11_FRAME_SIZE_BYTES
    counter, meta, samples = decode_semg_bt11_frame(raw)
    assert counter == 440
    assert meta == bytes.fromhex("6F797F7F7FCD470A")
    assert len(samples) == 10
    assert samples[0].channels == (0x78, 0x79, 0x7D, 0x79, 0x7D, 0x79, 0x7B, 0x79)
    assert samples[-1].channels == (0x79, 0x7A, 0x7D, 0x7A, 0x7D, 0x76, 0x7A, 0x79)
    assert decode_semg_payload(raw) == samples

    # Also accept frames where bytes [4:6] vary (e.g. 01 2A observed on live BT-11)
    alt_header = bytearray(raw)
    alt_header[4:6] = b"\x01\x2a"
    counter2, _, samples2 = decode_semg_bt11_frame(bytes(alt_header))
    assert counter2 == 440
    assert samples2 == samples
