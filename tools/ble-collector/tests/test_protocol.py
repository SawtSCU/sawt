"""Focused tests for pure-Python XIAO-IMU packet decoding and unit conversions."""

from __future__ import annotations

import struct

import pytest

from sawt_ble_collector.protocol import (
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
    PacketDecodeError,
    SEMG_BT11_FRAME_SIZE_BYTES,
    SEMG_BT11_PAYLOAD_LENGTH,
    SEMG_PACKET_SIZE_BYTES,
    SemgBt11Frame,
    SemgBt11StreamReassembler,
    SemgSample,
    decode_imu_packet,
    decode_imu_packets,
    decode_semg_bt11_frame,
    decode_semg_packet,
    decode_semg_payload,
    encode_imu_packet,
    encode_semg_bt11_frame,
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
    frame = decode_semg_bt11_frame(raw)
    assert frame.length == SEMG_BT11_PAYLOAD_LENGTH
    assert frame.timestamp_ms == 0x000255B8  # 153016 ms
    assert frame.accel_xyz == (0x01, 0x6F, 0x79)
    assert frame.gyro_xyz == (0x7F, 0x7F, 0x7F)
    assert frame.angles_pry == (0xCD, 0x47, 0x0A)
    assert frame.battery_level == 0x52  # 82%
    assert len(frame.samples) == 10
    assert frame.samples[0].channels == (0x78, 0x79, 0x7D, 0x79, 0x7D, 0x79, 0x7B, 0x79)
    # Channel 5 crosses 0x7F -> 0x81 -> 0x84 -> 0x86 smoothly, confirming unsigned uint8
    assert [s.channels[5] for s in frame.samples[:6]] == [121, 124, 127, 129, 132, 134]
    assert frame.samples[-1].channels == (0x79, 0x7A, 0x7D, 0x7A, 0x7D, 0x76, 0x7A, 0x79)
    assert decode_semg_payload(raw) == list(frame.samples)
    assert encode_semg_bt11_frame(frame) == raw

    # Accept timestamps whose high byte (raw[3]) is non-zero (> 16.7M ms)
    high_ts = bytearray(raw)
    high_ts[3:7] = bytes.fromhex("010255B8")
    frame2 = decode_semg_bt11_frame(bytes(high_ts))
    assert frame2.timestamp_ms == 0x010255B8
    assert frame2.samples == frame.samples


def test_decode_bt11_rejects_invalid_header_length_and_end_frame() -> None:
    valid = encode_semg_bt11_frame(
        SemgBt11Frame(
            length=SEMG_BT11_PAYLOAD_LENGTH,
            timestamp_ms=42,
            accel_xyz=(1, 2, 3),
            gyro_xyz=(127, 127, 127),
            angles_pry=(10, 20, 30),
            samples=tuple(SemgSample(channels=(125,) * 8) for _ in range(10)),
            battery_level=90,
        )
    )

    bad_header = bytearray(valid)
    bad_header[0:2] = b"\xaa\xab"
    with pytest.raises(PacketDecodeError, match="header"):
        decode_semg_bt11_frame(bytes(bad_header))

    bad_len = bytearray(valid)
    bad_len[2] = 0x5E
    with pytest.raises(PacketDecodeError, match="length"):
        decode_semg_bt11_frame(bytes(bad_len))

    bad_end = bytearray(valid)
    bad_end[97] = 0x54
    with pytest.raises(PacketDecodeError, match="end frame"):
        decode_semg_bt11_frame(bytes(bad_end))


def test_decode_imu_packets_unpacks_single_and_batched_samples() -> None:
    s1 = ImuSample(100, -200, 300, 10, -20, 30)
    s2 = ImuSample(400, -500, 600, 40, -50, 60)
    s3 = ImuSample(-1, 2, -3, 0, 125, -125)

    assert decode_imu_packets(encode_imu_packet(s1)) == [s1]
    batched = encode_imu_packet(s1) + encode_imu_packet(s2) + encode_imu_packet(s3)
    assert decode_imu_packets(batched) == [s1, s2, s3]

    for bad_payload in (b"", b"\x00" * 5, b"\x00" * 13):
        with pytest.raises(PacketDecodeError):
            decode_imu_packets(bad_payload)


def _make_valid_bt11_frame(timestamp_ms: int) -> bytes:
    return encode_semg_bt11_frame(
        SemgBt11Frame(
            length=SEMG_BT11_PAYLOAD_LENGTH,
            timestamp_ms=timestamp_ms,
            accel_xyz=(1, 2, 3),
            gyro_xyz=(127, 127, 127),
            angles_pry=(10, 20, 30),
            samples=tuple(SemgSample(channels=(125,) * 8) for _ in range(10)),
            battery_level=90,
        )
    )


def test_bt11_reassembler_handles_mtu20_fragmentation_and_split_header() -> None:
    raw1 = _make_valid_bt11_frame(100)
    raw2 = _make_valid_bt11_frame(120)
    stream = raw1 + raw2

    reassembler = SemgBt11StreamReassembler()
    decoded: list[SemgBt11Frame] = []
    bad: list[tuple[str, bytes]] = []

    # Feed in 20-byte MTU-23 chunks; raw2's AA AA header is split across chunk boundary
    for i in range(0, len(stream), 20):
        f, b = reassembler.feed(stream[i : i + 20])
        decoded.extend(f)
        bad.extend(b)

    assert bad == []
    assert [f.timestamp_ms for f in decoded] == [100, 120]
    assert reassembler.flush() == []


def test_bt11_reassembler_handles_coalesced_garbage_and_bad_frames() -> None:
    raw1 = _make_valid_bt11_frame(200)
    raw2 = _make_valid_bt11_frame(220)
    bad_len = bytearray(_make_valid_bt11_frame(210))
    bad_len[2] = 0x5E

    reassembler = SemgBt11StreamReassembler()
    # Leading garbage + valid frame + bad-length frame + valid frame in one notification
    frames, bad = reassembler.feed(b"\x01\x02\x03" + raw1 + bytes(bad_len) + raw2)
    assert [f.timestamp_ms for f in frames] == [200, 220]
    assert len(bad) == 2
    assert bad[0][1] == b"\x01\x02\x03"
    assert "length" in bad[1][0].lower()
    assert len(bad[1][1]) == 98

    # Trailing incomplete fragment reported on flush()
    frames2, bad2 = reassembler.feed(raw1[:30])
    assert frames2 == []
    assert bad2 == []
    trailing = reassembler.flush()
    assert len(trailing) == 1
    assert len(trailing[0][1]) == 30
