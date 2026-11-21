"""Tests for CSV packet output and honest session metadata."""

from __future__ import annotations

import csv
import json
from pathlib import Path

from sawt_ble_collector.protocol import (
    CONTRACT_VERSION,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
)
from sawt_ble_collector.storage import CSV_COLUMNS, SessionWriter


def test_session_writer_creates_csv_and_metadata(tmp_path: Path) -> None:
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        device_name="XIAO-IMU",
        device_address="AA:BB:CC:DD:EE:FF",
        firmware_version=None,
    ) as writer:
        writer.write_sample(
            ImuSample(100, -200, 1000, -15, 25, 0),
            host_receive_utc="2026-11-21T10:00:00.123456Z",
            host_receive_monotonic_ns=123456789,
        )
        writer.record_malformed_packet()
        session_dir = writer.session_dir

    csv_path = session_dir / "imu_packets.csv"
    metadata_path = session_dir / "metadata.json"
    assert csv_path.is_file()
    assert metadata_path.is_file()

    with csv_path.open("r", encoding="utf-8", newline="") as f:
        rows = list(csv.reader(f))

    assert tuple(rows[0]) == CSV_COLUMNS
    assert len(rows) == 2
    assert rows[1][0] == "2026-11-21T10:00:00.123456Z"
    assert rows[1][1] == "123456789"
    assert rows[1][2:8] == ["100", "-200", "1000", "-15", "25", "0"]
    assert rows[1][8:11] == ["0.100000", "-0.200000", "1.000000"]
    assert rows[1][11:14] == ["-1.500", "2.500", "0.000"]

    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
    assert metadata["contract_version"] == CONTRACT_VERSION
    assert metadata["modality"] == "imu_only"
    assert "host-side BLE notification receive times" in metadata["timing_note"]
    assert "no device timestamp or sequence number" in metadata["timing_note"]
    assert metadata["service_uuid"] == DEFAULT_SERVICE_UUID
    assert metadata["characteristic_uuid"] == DEFAULT_IMU_CHAR_UUID
    assert metadata["device"] == {"name": "XIAO-IMU", "address": "AA:BB:CC:DD:EE:FF"}
    assert metadata["firmware_version"] is None
    assert metadata["session_start_utc"] is not None
    assert metadata["session_end_utc"] is not None
    assert metadata["packets_received"] == 1
    assert metadata["malformed_packets_dropped"] == 1
    assert metadata["payload_format"]["device_timestamp_present"] is False
    assert metadata["payload_format"]["sequence_number_present"] is False

    # Confirm no direct participant identifier fields are stored.
    for forbidden_key in ("participant", "participant_name", "signer", "user_name", "email"):
        assert forbidden_key not in metadata
