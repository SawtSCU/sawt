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
from sawt_ble_collector.storage import (
    CSV_COLUMNS,
    INDEX_FILENAME,
    SessionWriter,
    SigningLabel,
    next_take_number,
    update_session_label,
    update_session_quality,
)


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
    assert metadata["signing_label"] is None
    assert metadata["payload_format"]["device_timestamp_present"] is False
    assert metadata["payload_format"]["sequence_number_present"] is False

    # Confirm no direct participant identifier fields are stored.
    for forbidden_key in ("participant", "participant_name", "signer", "user_name", "email"):
        assert forbidden_key not in metadata


def test_signing_label_new_and_existing_session(tmp_path: Path) -> None:
    label = SigningLabel.from_inputs(
        sentence_id="esl-001",
        sentence_text="  السلام عليكم  ",
        gloss="SALAM_ALAYKUM",
    )
    assert label == SigningLabel(
        sentence_text="السلام عليكم",
        sentence_id="esl-001",
        gloss="SALAM_ALAYKUM",
        participant_code=None,
        take=None,
    )

    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=label,
    ) as writer:
        session_dir = writer.session_dir

    metadata = json.loads((session_dir / "metadata.json").read_text(encoding="utf-8"))
    assert metadata["signing_label"] == {
        "sentence_id": "esl-001",
        "sentence_text": "السلام عليكم",
        "gloss": "SALAM_ALAYKUM",
        "participant_code": None,
        "take": None,
    }

    # Update an existing session's label
    updated_label = SigningLabel.from_inputs(
        sentence_id="esl-002",
        sentence_text="صباح الخير",
        take=2,
    )
    assert updated_label is not None
    updated = update_session_label(session_dir, updated_label)
    assert updated["signing_label"] == {
        "sentence_id": "esl-002",
        "sentence_text": "صباح الخير",
        "gloss": None,
        "participant_code": None,
        "take": 2,
    }
    reloaded = json.loads((session_dir / "metadata.json").read_text(encoding="utf-8"))
    assert reloaded["signing_label"] == updated["signing_label"]


def test_custom_sample_name_collision_safe_and_dataset_path(tmp_path: Path) -> None:
    label = SigningLabel.from_inputs(
        sentence_id="esl-010",
        gloss="HELLO",
        participant_code=1,
        take=1,
    )
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=label,
        sample_name="my custom/sample",
    ) as w1:
        dir1 = w1.session_dir
        csv1 = w1.csv_path

    assert dir1.parent == tmp_path / "esl-010" / "P01"
    assert dir1.name == "my_custom_sample"
    assert csv1.name == "my_custom_sample_imu.csv"

    # Second recording with identical sample_name must not overwrite the first
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=label,
        sample_name="my custom/sample",
    ) as w2:
        dir2 = w2.session_dir

    assert dir2.parent == tmp_path / "esl-010" / "P01"
    assert dir2.name == "my_custom_sample_02"

    # Auto naming convention when sample_name is omitted
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=label,
    ) as w3:
        dir3 = w3.session_dir
        csv3 = w3.csv_path

    assert dir3.parent == tmp_path / "esl-010" / "P01"
    assert dir3.name.startswith("take-01_")
    assert csv3.name == "esl-010_P01_take-01_imu.csv"


def test_dataset_organization_auto_take_index_and_quality_update(tmp_path: Path) -> None:
    assert (
        next_take_number(
            tmp_path,
            sentence_id="esl-001",
            participant_code="P01",
        )
        == 1
    )

    lbl1 = SigningLabel.from_inputs(
        sentence_id="esl-001",
        sentence_text="السلام عليكم",
        gloss="SALAM",
        participant_code="P01",
        take=1,
    )
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=lbl1,
    ) as w1:
        w1.write_sample(
            ImuSample(0, 0, 1000, 0, 0, 0),
            host_receive_utc="2026-11-21T10:00:00Z",
            host_receive_monotonic_ns=100,
        )
        dir1 = w1.session_dir
        csv1 = w1.csv_path

    assert dir1.parent == tmp_path / "esl-001" / "P01"
    assert dir1.name.startswith("take-01_")
    assert csv1.name == "esl-001_P01_take-01_imu.csv"

    assert (
        next_take_number(
            tmp_path,
            sentence_id="esl-001",
            participant_code="P01",
        )
        == 2
    )

    # Mark take-01 discarded and verify index.csv updates in-place without duplicating
    update_session_quality(dir1, "discarded", output_root=tmp_path)
    index_path = tmp_path / INDEX_FILENAME
    assert index_path.is_file()
    with index_path.open("r", encoding="utf-8", newline="") as f:
        rows = list(csv.DictReader(f))
    assert len(rows) == 1
    assert rows[0]["sentence_id"] == "esl-001"
    assert rows[0]["participant_code"] == "P01"
    assert rows[0]["take"] == "1"
    assert rows[0]["quality_status"] == "discarded"
    assert rows[0]["packets_received"] == "1"


def test_person_counter_formatting() -> None:
    lbl = SigningLabel.from_inputs(
        sentence_id="esl-001",
        participant_code="2",
        take=1,
    )
    assert lbl is not None
    assert lbl.participant_code == "P02"


def test_person_profiles_csv_crud(tmp_path: Path) -> None:
    from sawt_ble_collector.storage import (
        PERSONS_FILENAME,
        PersonProfile,
        load_person_profiles,
        next_person_number,
        upsert_person_profile,
    )

    assert next_person_number(tmp_path) == 1
    assert load_person_profiles(tmp_path) == []

    p1 = PersonProfile.from_inputs(
        participant=1,
        name="Omar",
        gender="Male",
        height_cm=178,
        size_category="Medium",
        age=24,
    )
    csv_path = upsert_person_profile(tmp_path, p1)
    assert csv_path == tmp_path / PERSONS_FILENAME
    assert csv_path.is_file()
    assert next_person_number(tmp_path) == 2

    loaded = load_person_profiles(tmp_path)
    assert len(loaded) == 1
    assert loaded[0].participant_code == "P01"
    assert loaded[0].name == "Omar"
    assert loaded[0].gender == "Male"
    assert loaded[0].height_cm == 178.0
    assert loaded[0].size_category == "Medium"
    assert loaded[0].age == 24

    # Update P01 in place
    p1_updated = PersonProfile.from_inputs(
        participant="P01",
        name="Omar Ali",
        gender="Male",
        height_cm=179,
        size_category="Large",
        age=25,
    )
    upsert_person_profile(tmp_path, p1_updated)
    reloaded = load_person_profiles(tmp_path)
    assert len(reloaded) == 1
    assert reloaded[0].name == "Omar Ali"
    assert reloaded[0].size_category == "Large"
    assert reloaded[0].age == 25


def test_person_sentence_takes_folder_structure(tmp_path: Path) -> None:
    lbl = SigningLabel.from_inputs(
        sentence_id="esl-001",
        participant_code=1,
        take=1,
    )
    with SessionWriter(
        tmp_path,
        service_uuid=DEFAULT_SERVICE_UUID,
        characteristic_uuid=DEFAULT_IMU_CHAR_UUID,
        signing_label=lbl,
        folder_structure="person_sentence_takes",
    ) as w:
        sdir = w.session_dir

    assert sdir.parent == tmp_path / "P01" / "esl-001"
    assert sdir.name.startswith("take-01_")
    assert (
        next_take_number(
            tmp_path,
            sentence_id="esl-001",
            participant_code="P01",
            folder_structure="person_sentence_takes",
        )
        == 2
    )
