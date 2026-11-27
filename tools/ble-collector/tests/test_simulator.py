"""End-to-end tests against the in-process XIAO-IMU GATT server simulator."""

from __future__ import annotations

import asyncio
import csv
import json
import logging
from pathlib import Path

from sawt_ble_collector.ble_client import (
    collect_dual_from_clients,
    collect_from_client,
)
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    SEMG_CONTRACT_STATUS,
    decode_imu_packet,
    decode_semg_bt11_frame,
    decode_semg_payload,
)
from sawt_ble_collector.simulator import (
    SimulatedSemgProGattServer,
    SimulatedXiaoImuGattServer,
    synthesize_semg_pro_packet,
    synthesize_xiao_imu_packet,
)
from sawt_ble_collector.storage import SigningLabel


def test_simulator_read_and_notify_collection(tmp_path: Path) -> None:
    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(interval_s=0.02) as server:
            # Verify BLERead support on the IMU characteristic.
            raw = await server.read_gatt_char(DEFAULT_IMU_CHAR_UUID)
            sample = decode_imu_packet(raw)
            assert 800 <= sample.accel_z_mg <= 1200

            summary = await collect_from_client(
                server,
                output_dir=tmp_path,
                service_uuid=DEFAULT_SERVICE_UUID,
                char_uuid=DEFAULT_IMU_CHAR_UUID,
                device_name=server.name,
                device_address=server.address,
                duration_s=0.15,
                simulated=True,
            )

        assert summary.packets_received >= 3
        assert summary.malformed_packets_dropped == 0
        assert summary.firmware_version is None

        with summary.csv_path.open("r", encoding="utf-8", newline="") as f:
            rows = list(csv.reader(f))
        assert len(rows) == summary.packets_received + 1

        metadata = json.loads(summary.metadata_path.read_text(encoding="utf-8"))
        assert metadata["simulated"] is True
        assert metadata["modality"] == "imu_only"
        assert metadata["packets_received"] == summary.packets_received

    asyncio.run(_run())


def test_simulator_malformed_packets_warn_and_continue(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.WARNING)

    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            interval_s=0.015,
            malformed_every_n=2,
            malformed_payload=b"\xAA\xBB\xCC",
        ) as server:
            summary = await collect_from_client(
                server,
                output_dir=tmp_path,
                service_uuid=DEFAULT_SERVICE_UUID,
                char_uuid=DEFAULT_IMU_CHAR_UUID,
                device_name=server.name,
                device_address=server.address,
                duration_s=0.14,
                simulated=True,
            )

        assert summary.packets_received >= 2
        assert summary.malformed_packets_dropped >= 2
        assert any(
            "Dropping malformed BLE packet" in rec.message for rec in caplog.records
        )

    asyncio.run(_run())


def test_simulator_optional_firmware_revision_is_read_only_when_exposed(
    tmp_path: Path,
) -> None:
    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            interval_s=0.02,
            firmware_revision="0.1.0-proto",
        ) as server:
            summary = await collect_from_client(
                server,
                output_dir=tmp_path,
                service_uuid=DEFAULT_SERVICE_UUID,
                char_uuid=DEFAULT_IMU_CHAR_UUID,
                device_name=server.name,
                device_address=server.address,
                duration_s=0.06,
                simulated=True,
            )

        assert summary.firmware_version == "0.1.0-proto"
        metadata = json.loads(summary.metadata_path.read_text(encoding="utf-8"))
        assert metadata["firmware_version"] == "0.1.0-proto"

    asyncio.run(_run())


def test_synthesize_xiao_imu_packet_decodes_cleanly() -> None:
    for tick in range(5):
        payload = synthesize_xiao_imu_packet(tick)
        sample = decode_imu_packet(payload)
        assert -2000 <= sample.accel_x_mg <= 2000
        assert -2000 <= sample.accel_y_mg <= 2000
        assert 500 <= sample.accel_z_mg <= 1500


def test_dual_imu_and_semg_simulator_collection(tmp_path: Path) -> None:
    async def _run() -> None:
        lbl = SigningLabel.from_inputs(
            sentence_id="esl-001",
            participant_code=1,
            take=1,
        )
        async with SimulatedXiaoImuGattServer(interval_s=0.02) as imu_srv, SimulatedSemgProGattServer(
            interval_s=0.015,
            malformed_every_n=4,
        ) as semg_srv:
            raw_semg = await semg_srv.read_gatt_char(DEFAULT_SEMG_CHAR_UUID)
            assert len(decode_semg_payload(raw_semg)) == 10
            assert len(decode_semg_payload(raw_semg)[0].channels) == 8

            summary = await collect_dual_from_clients(
                imu_srv,
                semg_srv,
                output_dir=tmp_path,
                imu_service_uuid=DEFAULT_SERVICE_UUID,
                imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
                semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
                imu_device_name=imu_srv.name,
                imu_device_address=imu_srv.address,
                semg_device_name=semg_srv.name,
                semg_device_address=semg_srv.address,
                duration_s=0.14,
                simulated=True,
                signing_label=lbl,
            )

        assert summary.packets_received >= 3
        assert summary.semg_packets_received >= 3
        assert summary.semg_malformed_packets_dropped >= 1
        assert summary.semg_csv_path is not None
        assert summary.semg_csv_path.is_file()
        assert summary.semg_csv_path.name == "esl-001_P01_take-01_semg.csv"

        with summary.semg_csv_path.open("r", encoding="utf-8", newline="") as f:
            semg_rows = list(csv.DictReader(f))
        assert len(semg_rows) == summary.semg_packets_received
        assert semg_rows[0]["accel_x"] == "1"
        assert semg_rows[0]["accel_y"] == "111"
        assert semg_rows[0]["accel_z"] == "121"
        assert semg_rows[0]["gyro_x"] == "127"
        assert semg_rows[0]["gyro_y"] == "127"
        assert semg_rows[0]["gyro_z"] == "127"
        assert semg_rows[0]["pitch"] == "205"
        assert semg_rows[0]["roll"] == "71"
        assert semg_rows[0]["yaw"] == "10"
        assert "battery_level" not in semg_rows[0]

        meta = json.loads(summary.metadata_path.read_text(encoding="utf-8"))
        assert meta["modality"] == "imu_and_semg_placeholder"
        assert meta["semg"]["contract_status"] == SEMG_CONTRACT_STATUS
        assert meta["semg_packets_received"] == summary.semg_packets_received

        with (tmp_path / "index.csv").open("r", encoding="utf-8", newline="") as f:
            rows = list(csv.DictReader(f))
        assert len(rows) == 1
        assert rows[0]["semg_file"] == "esl-001_P01_take-01_semg.csv"
        assert int(rows[0]["semg_packets_received"]) == summary.semg_packets_received

    asyncio.run(_run())


def test_synthesize_semg_pro_packet_decodes_cleanly() -> None:
    for tick in range(5):
        payload = synthesize_semg_pro_packet(tick)
        frame = decode_semg_bt11_frame(payload)
        assert frame.timestamp_ms == tick * 20
        assert frame.battery_level == 82
        assert len(frame.samples) == 10
        assert len(frame.samples[0].channels) == 8
