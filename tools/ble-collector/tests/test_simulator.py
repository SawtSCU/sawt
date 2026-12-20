"""End-to-end tests against the in-process XIAO-IMU GATT server simulator."""

from __future__ import annotations

import asyncio
import csv
import json
import logging
from pathlib import Path

from sawt_ble_collector.ble_client import collect_dual_from_clients
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    SEMG_CONTRACT_STATUS,
    decode_imu_frame,
    decode_imu_packet,
    decode_semg_bt11_frame,
    decode_semg_payload,
    encode_imu_frame,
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
        async with SimulatedXiaoImuGattServer(interval_s=0.02) as server, (
            SimulatedSemgProGattServer(interval_s=0.02)
        ) as semg_server:
            # Verify BLERead support on the IMU characteristic.
            raw = await server.read_gatt_char(DEFAULT_IMU_CHAR_UUID)
            frame = decode_imu_frame(raw)
            assert frame.n_samples >= 1
            assert 800 <= frame.samples[0].accel_z_mg <= 1200

            summary = await collect_dual_from_clients(
                server,
                semg_server,
                output_dir=tmp_path,
                imu_service_uuid=DEFAULT_SERVICE_UUID,
                imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
                semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
                imu_device_name=server.name,
                imu_device_address=server.address,
                semg_device_name=semg_server.name,
                semg_device_address=semg_server.address,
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
        ) as server, SimulatedSemgProGattServer(interval_s=0.02) as semg_server:
            summary = await collect_dual_from_clients(
                server,
                semg_server,
                output_dir=tmp_path,
                imu_service_uuid=DEFAULT_SERVICE_UUID,
                imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
                semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
                imu_device_name=server.name,
                imu_device_address=server.address,
                semg_device_name=semg_server.name,
                semg_device_address=semg_server.address,
                duration_s=0.14,
                simulated=True,
            )

        assert summary.packets_received >= 2
        assert summary.malformed_packets_dropped >= 2
        assert any(
            "Dropping malformed IMU packet" in rec.message for rec in caplog.records
        )

    asyncio.run(_run())


def test_simulator_optional_firmware_revision_is_read_only_when_exposed(
    tmp_path: Path,
) -> None:
    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            interval_s=0.02,
            firmware_revision="0.1.0-proto",
        ) as server, SimulatedSemgProGattServer(interval_s=0.02) as semg_server:
            summary = await collect_dual_from_clients(
                server,
                semg_server,
                output_dir=tmp_path,
                imu_service_uuid=DEFAULT_SERVICE_UUID,
                imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
                semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
                imu_device_name=server.name,
                imu_device_address=server.address,
                semg_device_name=semg_server.name,
                semg_device_address=semg_server.address,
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


def test_collect_dual_absorbs_fragmented_semg_batched_imu_and_logs_bad_packets(
    tmp_path: Path,
) -> None:
    from sawt_ble_collector.protocol import BadPacketRecord, ImuSample, encode_imu_packet

    class _FakeChar:
        def __init__(self, uuid: str) -> None:
            self.uuid = uuid
            self.properties = ["notify"]

    class _FakeService:
        def __init__(self, uuid: str, char_uuid: str) -> None:
            self.uuid = uuid
            self.characteristics = [_FakeChar(char_uuid)]

    class _FakeServices:
        def __init__(self, service_uuid: str, char_uuid: str) -> None:
            self._svc = _FakeService(service_uuid, char_uuid)

        def __iter__(self):
            return iter([self._svc])

        def get_service(self, uuid: str):
            return self._svc if uuid.lower() == self._svc.uuid.lower() else None

        def get_characteristic(self, uuid: str):
            char = self._svc.characteristics[0]
            return char if uuid.lower() == char.uuid.lower() else None

    class _BurstClient:
        def __init__(self, svc: str, char: str, payloads: list[bytes], mtu: int) -> None:
            self.is_connected = True
            self.services = _FakeServices(svc, char)
            self._payloads = payloads
            self.mtu_size = mtu

        async def read_gatt_char(self, _uuid: str) -> bytearray:
            raise RuntimeError("no firmware char")

        async def start_notify(self, _char: str, callback) -> None:
            for p in self._payloads:
                callback(0, bytearray(p))

        async def stop_notify(self, _char: str) -> None:
            return None

    # 1 framed notification with 3 samples + 1 malformed 5-byte notification
    imu_batch = encode_imu_frame(
        0,
        0,
        0,
        (
            ImuSample(10, 20, 30, 1, 2, 3),
            ImuSample(40, 50, 60, 4, 5, 6),
            ImuSample(70, 80, 90, 7, 8, 9),
        ),
    )
    imu_client = _BurstClient(
        DEFAULT_SERVICE_UUID,
        DEFAULT_IMU_CHAR_UUID,
        [imu_batch, b"\xde\xad\xbe\xef\x00"],
        mtu=247,
    )

    # 2 BT-11 frames fragmented into 20-byte chunks + 1 trailing 4-byte garbage chunk
    semg_stream = synthesize_semg_pro_packet(0) + synthesize_semg_pro_packet(1)
    semg_chunks = [semg_stream[i : i + 20] for i in range(0, len(semg_stream), 20)]
    semg_chunks.append(b"\x01\x02\x03\x04")
    semg_client = _BurstClient(
        DEFAULT_SEMG_SERVICE_UUID,
        DEFAULT_SEMG_CHAR_UUID,
        semg_chunks,
        mtu=23,
    )

    seen_bad: list[BadPacketRecord] = []
    seen_mtus: dict[str, int | None] = {}

    async def _run() -> None:
        stop = asyncio.Event()
        stop.set()
        summary = await collect_dual_from_clients(
            imu_client,
            semg_client,
            output_dir=tmp_path,
            imu_service_uuid=DEFAULT_SERVICE_UUID,
            imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
            semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
            semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
            stop_event=stop,
            simulated=False,
            on_bad_packet=seen_bad.append,
            on_mtu=lambda dev, mtu: seen_mtus.__setitem__(dev, mtu),
        )

        assert summary.packets_received == 3
        assert summary.malformed_packets_dropped == 1
        assert summary.semg_packets_received == 20  # 2 frames x 10 samples
        assert summary.semg_malformed_packets_dropped == 1
        assert summary.imu_mtu == 247
        assert summary.semg_mtu == 23
        assert seen_mtus == {"imu": 247, "semg": 23}
        assert summary.bad_packets_path is not None
        assert summary.bad_packets_path.is_file()

        lines = [
            json.loads(line)
            for line in summary.bad_packets_path.read_text(encoding="utf-8").splitlines()
            if line.strip()
        ]
        assert len(lines) == 2
        assert {row["device"] for row in lines} == {"imu", "semg"}
        assert any(row["raw_hex"] == "de ad be ef 00" for row in lines)
        assert len(seen_bad) == 2

        meta = json.loads(summary.metadata_path.read_text(encoding="utf-8"))
        assert meta["mtu_size"] == 247
        assert meta["semg"]["mtu_size"] == 23
        assert meta["bad_packets_file"] == "bad_packets.jsonl"

    asyncio.run(_run())


def test_collect_dual_high_rate_zero_loss(tmp_path: Path) -> None:
    """Verify sustained high-rate IMU + fragmented BT-11 sEMG ingestion drops zero samples."""
    import time
    from sawt_ble_collector.protocol import ImuSample, encode_imu_packet

    class _FakeChar:
        def __init__(self, uuid: str) -> None:
            self.uuid = uuid
            self.properties = ["notify"]

    class _FakeService:
        def __init__(self, uuid: str, char_uuid: str) -> None:
            self.uuid = uuid
            self.characteristics = [_FakeChar(char_uuid)]

    class _FakeServices:
        def __init__(self, service_uuid: str, char_uuid: str) -> None:
            self._svc = _FakeService(service_uuid, char_uuid)

        def __iter__(self):
            return iter([self._svc])

        def get_service(self, uuid: str):
            return self._svc if uuid.lower() == self._svc.uuid.lower() else None

        def get_characteristic(self, uuid: str):
            char = self._svc.characteristics[0]
            return char if uuid.lower() == char.uuid.lower() else None

    class _HighRateClient:
        def __init__(self, svc: str, char: str, payloads: list[bytes], mtu: int) -> None:
            self.is_connected = True
            self.services = _FakeServices(svc, char)
            self._payloads = payloads
            self.mtu_size = mtu
            self._cb = None

        async def read_gatt_char(self, _uuid: str) -> bytearray:
            raise RuntimeError("no firmware char")

        async def start_notify(self, _char: str, callback) -> None:
            self._cb = callback

        async def stop_notify(self, _char: str) -> None:
            return None

        def push_all(self) -> None:
            assert self._cb is not None
            for p in self._payloads:
                self._cb(0, bytearray(p))

    # 2,000 IMU samples (500 batched 4-sample framed notifications)
    sample = ImuSample(100, -200, 300, 10, -20, 30)
    imu_payloads = [
        encode_imu_frame(i, i * 4, i * 4000, (sample, sample, sample, sample))
        for i in range(500)
    ]
    imu_client = _HighRateClient(
        DEFAULT_SERVICE_UUID, DEFAULT_IMU_CHAR_UUID, imu_payloads, mtu=247
    )

    # 400 BT-11 frames (4,000 sEMG samples) fragmented into 20-byte MTU-23 chunks
    semg_stream = b"".join(synthesize_semg_pro_packet(i) for i in range(400))
    semg_chunks = [semg_stream[i : i + 20] for i in range(0, len(semg_stream), 20)]
    semg_client = _HighRateClient(
        DEFAULT_SEMG_SERVICE_UUID, DEFAULT_SEMG_CHAR_UUID, semg_chunks, mtu=23
    )

    imu_cb_count = 0
    semg_frame_cb_count = 0

    def _on_imu(_s, _u, _m) -> None:
        nonlocal imu_cb_count
        imu_cb_count += 1

    def _on_semg_frame(_f, _u, _m) -> None:
        nonlocal semg_frame_cb_count
        semg_frame_cb_count += 1

    async def _run() -> None:
        stop = asyncio.Event()

        async def _drive() -> None:
            await asyncio.sleep(0.01)
            imu_client.push_all()
            semg_client.push_all()
            stop.set()

        t0 = time.perf_counter()
        driver = asyncio.create_task(_drive())
        summary = await collect_dual_from_clients(
            imu_client,
            semg_client,
            output_dir=tmp_path,
            imu_service_uuid=DEFAULT_SERVICE_UUID,
            imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
            semg_service_uuid=DEFAULT_SEMG_SERVICE_UUID,
            semg_char_uuid=DEFAULT_SEMG_CHAR_UUID,
            stop_event=stop,
            simulated=False,
            on_sample=_on_imu,
            on_semg_frame=_on_semg_frame,
        )
        await driver
        elapsed = time.perf_counter() - t0

        assert summary.packets_received == 2000
        assert summary.malformed_packets_dropped == 0
        assert summary.semg_packets_received == 4000
        assert summary.semg_malformed_packets_dropped == 0
        assert summary.bad_packets_path is None
        assert imu_cb_count == 2000
        assert semg_frame_cb_count == 400

        with summary.csv_path.open("r", encoding="utf-8", newline="") as f:
            imu_rows = sum(1 for _ in f) - 1
        assert summary.semg_csv_path is not None
        with summary.semg_csv_path.open("r", encoding="utf-8", newline="") as f:
            semg_rows = sum(1 for _ in f) - 1
        assert imu_rows == 2000
        assert semg_rows == 4000
        assert elapsed < 5.0

    asyncio.run(_run())
