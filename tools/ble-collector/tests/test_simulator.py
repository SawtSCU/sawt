"""End-to-end tests against the in-process XIAO-IMU GATT server simulator."""

from __future__ import annotations

import asyncio
import csv
import json
import logging
from pathlib import Path

from sawt_ble_collector.ble_client import collect_from_client
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    decode_imu_packet,
)
from sawt_ble_collector.simulator import (
    SimulatedXiaoImuGattServer,
    synthesize_xiao_imu_packet,
)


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
