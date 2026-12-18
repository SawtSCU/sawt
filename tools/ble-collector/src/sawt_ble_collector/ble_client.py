"""Bleak BLE scanning, device selection, and IMU notification collection."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from dataclasses import dataclass
import logging
from pathlib import Path
import queue
import threading
import time
from typing import Any, Literal, Protocol

from bleak import BleakClient, BleakScanner

from sawt_ble_collector.protocol import (
    BadPacketRecord,
    DEFAULT_DEVICE_NAME_PREFIXES,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_DEVICE_NAME_TOKENS,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    FIRMWARE_REVISION_CHAR_UUID,
    ImuSample,
    PacketDecodeError,
    SEMG_PACKET_SIZE_BYTES,
    SemgBt11Frame,
    SemgBt11StreamReassembler,
    SemgSample,
    decode_imu_packets,
    decode_semg_packet,
)
from sawt_ble_collector.storage import (
    FolderStructure,
    QualityStatus,
    SessionWriter,
    SigningLabel,
    utc_now_iso,
)

logger = logging.getLogger(__name__)


@dataclass(frozen=True, slots=True)
class DiscoveredDevice:
    """Summary of a BLE peripheral returned from scanning."""

    name: str | None
    address: str
    rssi: int | None
    service_uuids: tuple[str, ...]
    ble_device: Any = None


@dataclass(frozen=True, slots=True)
class CollectionSummary:
    """Result summary returned after a collection session closes."""

    session_dir: Path
    csv_path: Path
    metadata_path: Path
    packets_received: int
    malformed_packets_dropped: int
    firmware_version: str | None
    semg_csv_path: Path | None = None
    semg_packets_received: int = 0
    semg_malformed_packets_dropped: int = 0
    semg_firmware_version: str | None = None
    bad_packets_path: Path | None = None
    imu_mtu: int | None = None
    semg_mtu: int | None = None


class BleGattClient(Protocol):
    """Minimal async GATT client surface shared by BleakClient and the simulator."""

    @property
    def is_connected(self) -> bool: ...

    @property
    def services(self) -> Any: ...

    async def read_gatt_char(self, char_specifier: str) -> bytearray: ...

    async def start_notify(self, char_specifier: str, callback: Any) -> None: ...

    async def stop_notify(self, char_specifier: str) -> None: ...


def is_sawt_device(
    name: str | None,
    service_uuids: tuple[str, ...],
    *,
    service_uuid: str = DEFAULT_SERVICE_UUID,
    name_prefixes: tuple[str, ...] = DEFAULT_DEVICE_NAME_PREFIXES,
) -> bool:
    """Return True if a peripheral matches Sawt/XIAO/IMU naming or service UUID."""
    target_service = service_uuid.lower()
    if any(u.lower() == target_service for u in service_uuids):
        return True
    if name:
        lowered = name.lower()
        generic_tokens = tuple(p.lower() for p in name_prefixes) + ("xiao", "imu", "armband")
        return any(token in lowered for token in generic_tokens)
    return False


def is_semg_device(
    name: str | None,
    service_uuids: tuple[str, ...],
    *,
    service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
    name_tokens: tuple[str, ...] = DEFAULT_SEMG_DEVICE_NAME_TOKENS,
) -> bool:
    """Return True if a peripheral matches SEMG PRO naming or service UUID."""
    target_service = service_uuid.lower()
    if any(u.lower() == target_service for u in service_uuids):
        return True
    if name:
        lowered = name.lower()
        return any(token.lower() in lowered for token in name_tokens)
    return False


async def scan_devices(
    *,
    timeout: float = 5.0,
    service_uuid: str = DEFAULT_SERVICE_UUID,
    include_all: bool = False,
    hide_unnamed: bool = False,
) -> list[DiscoveredDevice]:
    """Scan for nearby BLE peripherals using Bleak.

    By default returns devices matching Sawt/XIAO/IMU naming or service_uuid.
    Set include_all=True to return all nearby BLE devices (optionally filtering
    out unnamed devices that do not advertise service_uuid via hide_unnamed=True).
    Results are sorted with Sawt/IMU matches first, then named devices by
    strongest RSSI, then unnamed devices by strongest RSSI.
    """
    discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
    results: list[DiscoveredDevice] = []
    for device, adv in discovered.values():
        name = device.name or getattr(adv, "local_name", None)
        uuids = tuple(getattr(adv, "service_uuids", None) or ())
        rssi = getattr(adv, "rssi", None)
        matched = is_sawt_device(name, uuids, service_uuid=service_uuid)
        if not include_all and not matched:
            continue
        if hide_unnamed and not name and not matched:
            continue
        results.append(
            DiscoveredDevice(
                name=name,
                address=device.address,
                rssi=rssi,
                service_uuids=uuids,
                ble_device=device,
            )
        )

    results.sort(
        key=lambda d: (
            not is_sawt_device(d.name, d.service_uuids, service_uuid=service_uuid),
            d.name is None or not d.name.strip(),
            -(d.rssi if d.rssi is not None else -999),
            (d.name or "").lower(),
            d.address,
        )
    )
    return results


async def scan_semg_devices(
    *,
    timeout: float = 5.0,
    service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
    include_all: bool = False,
    hide_unnamed: bool = False,
) -> list[DiscoveredDevice]:
    """Scan for nearby SEMG PRO BLE peripherals, sorted with SEMG matches first."""
    all_devices = await scan_devices(
        timeout=timeout,
        service_uuid=service_uuid,
        include_all=True,
        hide_unnamed=False,
    )
    results: list[DiscoveredDevice] = []
    for dev in all_devices:
        matched = is_semg_device(dev.name, dev.service_uuids, service_uuid=service_uuid)
        if not include_all and not matched:
            continue
        if hide_unnamed and not dev.name and not matched:
            continue
        results.append(dev)

    results.sort(
        key=lambda d: (
            not is_semg_device(d.name, d.service_uuids, service_uuid=service_uuid),
            d.name is None or not d.name.strip(),
            -(d.rssi if d.rssi is not None else -999),
            (d.name or "").lower(),
            d.address,
        )
    )
    return results


async def resolve_device(
    device_query: str | None,
    *,
    timeout: float = 5.0,
    service_uuid: str = DEFAULT_SERVICE_UUID,
) -> DiscoveredDevice:
    """Find a single target BLE device by address, advertised name, or auto-discovery.

    Raises RuntimeError with an actionable message if zero or multiple devices match.
    """
    if device_query is None:
        matches = await scan_devices(
            timeout=timeout, service_uuid=service_uuid, include_all=False
        )
        if not matches:
            raise RuntimeError(
                "No Sawt or XIAO-IMU BLE devices found. "
                "Power on the armband and click 'Scan Both' in the GUI."
            )
        if len(matches) > 1:
            candidates = ", ".join(
                f"{d.name or '<unnamed>'} ({d.address})" for d in matches
            )
            raise RuntimeError(
                f"Multiple matching BLE devices found: {candidates}. "
                "Select a specific device from the dropdown in the GUI."
            )
        return matches[0]

    query = device_query.strip().lower()
    all_devices = await scan_devices(
        timeout=timeout, service_uuid=service_uuid, include_all=True
    )
    matches = [
        d
        for d in all_devices
        if d.address.lower() == query or (d.name is not None and d.name.lower() == query)
    ]
    if not matches:
        matches = [
            d
            for d in all_devices
            if query in d.address.lower() or (d.name is not None and query in d.name.lower())
        ]
    if not matches:
        raise RuntimeError(
            f"BLE device '{device_query}' not found during {timeout:.1f}s scan. "
            "Click 'Scan Both' in the GUI to list nearby devices."
        )
    if len(matches) > 1:
        candidates = ", ".join(
            f"{d.name or '<unnamed>'} ({d.address})" for d in matches
        )
        raise RuntimeError(
            f"Multiple devices matched '{device_query}': {candidates}. "
            "Select a specific device by BLE address in the GUI."
        )
    return matches[0]


async def _try_read_firmware_version(client: BleGattClient) -> str | None:
    """Read standard BLE DIS Firmware Revision (0x2A26) only if exposed and readable."""
    char = client.services.get_characteristic(FIRMWARE_REVISION_CHAR_UUID)
    if char is None or "read" not in char.properties:
        return None
    try:
        raw = await client.read_gatt_char(FIRMWARE_REVISION_CHAR_UUID)
        value = bytes(raw).decode("utf-8", errors="replace").strip("\x00 \r\n\t")
        return value or None
    except Exception as exc:  # noqa: BLE001 - optional characteristic read
        logger.debug("Optional firmware revision read failed: %s", exc)
        return None


def _verify_imu_characteristic(
    client: BleGattClient,
    *,
    service_uuid: str,
    char_uuid: str,
) -> None:
    """Ensure the expected IMU service and notify-capable characteristic exist."""
    service = client.services.get_service(service_uuid)
    if service is None:
        raise RuntimeError(
            f"Configured BLE service {service_uuid} not found on device."
        )

    char = client.services.get_characteristic(char_uuid)
    if char is None:
        raise RuntimeError(
            f"Configured BLE characteristic {char_uuid} not found on device."
        )
    if "notify" not in char.properties:
        raise RuntimeError(
            f"BLE characteristic {char_uuid} does not support notifications "
            f"(properties: {char.properties})."
        )


def _try_read_mtu_size(client: Any) -> int | None:
    """Best-effort lookup of negotiated ATT MTU size on a connected BLE client."""
    try:
        mtu = getattr(client, "mtu_size", None)
    except Exception:  # noqa: BLE001
        return None
    if isinstance(mtu, int) and mtu > 0:
        return mtu
    return None


async def collect_from_client(
    client: BleGattClient,
    *,
    output_dir: Path,
    service_uuid: str = DEFAULT_SERVICE_UUID,
    char_uuid: str = DEFAULT_IMU_CHAR_UUID,
    device_name: str | None = None,
    device_address: str | None = None,
    duration_s: float | None = None,
    stop_event: asyncio.Event | None = None,
    disconnected_event: asyncio.Event | None = None,
    simulated: bool = False,
    signing_label: SigningLabel | None = None,
    sample_name: str | None = None,
    quality_status: QualityStatus = "valid",
    folder_structure: FolderStructure = "sentence_person_takes",
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
    on_bad_packet: Callable[[BadPacketRecord], None] | None = None,
    on_mtu: Callable[[str, int | None], None] | None = None,
) -> CollectionSummary:
    """Subscribe to IMU notifications on an already-connected GATT client.

    Decodes each 12*N-byte packet off the BLE callback thread via a dedicated
    writer queue, logs and persists malformed payloads to bad_packets.jsonl,
    and always stops notifications and drains queued packets before closing.
    """
    if duration_s is not None and duration_s <= 0:
        raise ValueError("duration_s must be positive when specified")

    _verify_imu_characteristic(
        client, service_uuid=service_uuid, char_uuid=char_uuid
    )
    firmware_version = await _try_read_firmware_version(client)
    imu_mtu = _try_read_mtu_size(client)
    if on_mtu is not None:
        on_mtu("imu", imu_mtu)

    writer = SessionWriter(
        output_dir,
        service_uuid=service_uuid,
        characteristic_uuid=char_uuid,
        device_name=device_name,
        device_address=device_address,
        firmware_version=firmware_version,
        simulated=simulated,
        signing_label=signing_label,
        sample_name=sample_name,
        quality_status=quality_status,
        folder_structure=folder_structure,
        mtu_size=imu_mtu,
    )

    raw_queue: queue.SimpleQueue[tuple[str, int, bytes] | None] = queue.SimpleQueue()

    def _drain_imu() -> None:
        while True:
            item = raw_queue.get()
            if item is None:
                break
            receive_utc, receive_monotonic_ns, raw_bytes = item
            try:
                samples = decode_imu_packets(raw_bytes)
            except PacketDecodeError as exc:
                record = BadPacketRecord(
                    device="imu",
                    host_receive_utc=receive_utc,
                    host_receive_monotonic_ns=receive_monotonic_ns,
                    length=len(raw_bytes),
                    reason=str(exc),
                    raw_hex=raw_bytes.hex(" "),
                )
                writer.record_bad_packet(record)
                logger.warning("Dropping malformed BLE packet: %s", exc)
                if on_bad_packet is not None:
                    on_bad_packet(record)
                if on_malformed is not None:
                    on_malformed(str(exc))
                continue

            for sample in samples:
                writer.write_sample(
                    sample,
                    host_receive_utc=receive_utc,
                    host_receive_monotonic_ns=receive_monotonic_ns,
                )
                if on_sample is not None:
                    on_sample(sample, receive_utc, receive_monotonic_ns)

    writer_thread = threading.Thread(
        target=_drain_imu, name="sawt-imu-writer", daemon=True
    )
    writer_thread.start()

    def _on_notification(_sender: Any, data: bytearray) -> None:
        # Capture host receive time immediately and enqueue raw bytes off-thread.
        raw_queue.put((utc_now_iso(), time.monotonic_ns(), bytes(data)))

    subscribed = False
    try:
        await client.start_notify(char_uuid, _on_notification)
        subscribed = True
        logger.info(
            "Collecting IMU notifications from %s (%s, mtu=%s) into %s",
            device_name or "<unnamed>",
            device_address or "<unknown>",
            imu_mtu,
            writer.session_dir,
        )

        waiters: list[asyncio.Task[Any]] = []
        if stop_event is not None:
            waiters.append(asyncio.create_task(stop_event.wait()))
        if disconnected_event is not None:
            waiters.append(asyncio.create_task(disconnected_event.wait()))

        if duration_s is not None:
            if waiters:
                _done, pending = await asyncio.wait(
                    waiters, timeout=duration_s, return_when=asyncio.FIRST_COMPLETED
                )
                for task in pending:
                    task.cancel()
            else:
                await asyncio.sleep(duration_s)
        elif waiters:
            _done, pending = await asyncio.wait(
                waiters, return_when=asyncio.FIRST_COMPLETED
            )
            for task in pending:
                task.cancel()
        else:
            # Wait indefinitely until cancelled (e.g., Ctrl+C).
            await asyncio.Event().wait()

        if disconnected_event is not None and disconnected_event.is_set():
            logger.warning("BLE peripheral disconnected; ending session cleanly.")
    finally:
        if subscribed and client.is_connected:
            try:
                await client.stop_notify(char_uuid)
            except Exception as exc:  # noqa: BLE001 - best-effort cleanup on shutdown
                logger.debug("Error stopping notifications during cleanup: %s", exc)
        raw_queue.put(None)
        await asyncio.to_thread(writer_thread.join)
        writer.close()

    return CollectionSummary(
        session_dir=writer.session_dir,
        csv_path=writer.csv_path,
        metadata_path=writer.metadata_path,
        packets_received=writer.packets_received,
        malformed_packets_dropped=writer.malformed_packets_dropped,
        firmware_version=firmware_version,
        bad_packets_path=writer.bad_packets_path,
        imu_mtu=imu_mtu,
    )


async def collect_dual_from_clients(
    imu_client: BleGattClient,
    semg_client: BleGattClient,
    *,
    output_dir: Path,
    imu_service_uuid: str = DEFAULT_SERVICE_UUID,
    imu_char_uuid: str = DEFAULT_IMU_CHAR_UUID,
    semg_service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
    semg_char_uuid: str = DEFAULT_SEMG_CHAR_UUID,
    imu_device_name: str | None = None,
    imu_device_address: str | None = None,
    semg_device_name: str | None = None,
    semg_device_address: str | None = None,
    duration_s: float | None = None,
    stop_event: asyncio.Event | None = None,
    disconnected_event: asyncio.Event | None = None,
    simulated: bool = False,
    signing_label: SigningLabel | None = None,
    sample_name: str | None = None,
    quality_status: QualityStatus = "valid",
    folder_structure: FolderStructure = "sentence_person_takes",
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
    on_semg_sample: Callable[[SemgSample, str, int], None] | None = None,
    on_semg_frame: Callable[[SemgBt11Frame, str, int], None] | None = None,
    on_semg_malformed: Callable[[str], None] | None = None,
    on_bad_packet: Callable[[BadPacketRecord], None] | None = None,
    on_mtu: Callable[[str, int | None], None] | None = None,
) -> CollectionSummary:
    """Subscribe to both IMU and 8-channel sEMG notifications simultaneously."""
    if duration_s is not None and duration_s <= 0:
        raise ValueError("duration_s must be positive when specified")

    _verify_imu_characteristic(
        imu_client, service_uuid=imu_service_uuid, char_uuid=imu_char_uuid
    )
    _verify_imu_characteristic(
        semg_client, service_uuid=semg_service_uuid, char_uuid=semg_char_uuid
    )
    imu_fw = await _try_read_firmware_version(imu_client)
    semg_fw = await _try_read_firmware_version(semg_client)
    imu_mtu = _try_read_mtu_size(imu_client)
    semg_mtu = _try_read_mtu_size(semg_client)
    if on_mtu is not None:
        on_mtu("imu", imu_mtu)
        on_mtu("semg", semg_mtu)

    writer = SessionWriter(
        output_dir,
        service_uuid=imu_service_uuid,
        characteristic_uuid=imu_char_uuid,
        device_name=imu_device_name,
        device_address=imu_device_address,
        firmware_version=imu_fw,
        simulated=simulated,
        signing_label=signing_label,
        sample_name=sample_name,
        quality_status=quality_status,
        folder_structure=folder_structure,
        enable_semg=True,
        semg_service_uuid=semg_service_uuid,
        semg_characteristic_uuid=semg_char_uuid,
        semg_device_name=semg_device_name,
        semg_device_address=semg_device_address,
        semg_firmware_version=semg_fw,
        mtu_size=imu_mtu,
        semg_mtu_size=semg_mtu,
    )

    raw_queue: queue.SimpleQueue[
        tuple[Literal["imu", "semg"], str, int, bytes] | None
    ] = queue.SimpleQueue()
    reassembler = SemgBt11StreamReassembler()

    def _emit_bad(
        device: Literal["imu", "semg"],
        receive_utc: str,
        receive_monotonic_ns: int,
        reason: str,
        bad_bytes: bytes,
    ) -> None:
        record = BadPacketRecord(
            device=device,
            host_receive_utc=receive_utc,
            host_receive_monotonic_ns=receive_monotonic_ns,
            length=len(bad_bytes),
            reason=reason,
            raw_hex=bad_bytes.hex(" "),
        )
        writer.record_bad_packet(record)
        logger.warning(
            "Dropping malformed %s packet (%d B): %s",
            device.upper(),
            len(bad_bytes),
            reason,
        )
        if on_bad_packet is not None:
            on_bad_packet(record)
        if device == "imu" and on_malformed is not None:
            on_malformed(reason)
        elif device == "semg" and on_semg_malformed is not None:
            on_semg_malformed(reason)

    def _drain_dual() -> None:
        last_semg_utc = utc_now_iso()
        last_semg_mono_ns = time.monotonic_ns()
        while True:
            item = raw_queue.get()
            if item is None:
                break
            device, receive_utc, receive_monotonic_ns, raw_bytes = item
            if device == "imu":
                try:
                    samples = decode_imu_packets(raw_bytes)
                except PacketDecodeError as exc:
                    _emit_bad("imu", receive_utc, receive_monotonic_ns, str(exc), raw_bytes)
                    continue
                for sample in samples:
                    writer.write_sample(
                        sample,
                        host_receive_utc=receive_utc,
                        host_receive_monotonic_ns=receive_monotonic_ns,
                    )
                    if on_sample is not None:
                        on_sample(sample, receive_utc, receive_monotonic_ns)
            else:
                last_semg_utc = receive_utc
                last_semg_mono_ns = receive_monotonic_ns
                # Legacy 16-byte <8h placeholder packet (only when stream buffer is empty)
                if reassembler.pending_bytes == 0 and len(raw_bytes) == SEMG_PACKET_SIZE_BYTES:
                    try:
                        legacy_sample = decode_semg_packet(raw_bytes)
                    except PacketDecodeError as exc:
                        _emit_bad("semg", receive_utc, receive_monotonic_ns, str(exc), raw_bytes)
                        continue
                    writer.write_semg_sample(
                        legacy_sample,
                        host_receive_utc=receive_utc,
                        host_receive_monotonic_ns=receive_monotonic_ns,
                    )
                    if on_semg_sample is not None:
                        on_semg_sample(legacy_sample, receive_utc, receive_monotonic_ns)
                    continue

                frames, bad_chunks = reassembler.feed(raw_bytes)
                for reason, bad_bytes in bad_chunks:
                    _emit_bad("semg", receive_utc, receive_monotonic_ns, reason, bad_bytes)
                for frame in frames:
                    for sample in frame.samples:
                        writer.write_semg_sample(
                            sample,
                            host_receive_utc=receive_utc,
                            host_receive_monotonic_ns=receive_monotonic_ns,
                            device_timestamp_ms=frame.timestamp_ms,
                            accel_xyz=frame.accel_xyz,
                            gyro_xyz=frame.gyro_xyz,
                            angles_pry=frame.angles_pry,
                        )
                    if on_semg_frame is not None:
                        on_semg_frame(frame, receive_utc, receive_monotonic_ns)
                    if on_semg_sample is not None and frame.samples:
                        on_semg_sample(frame.samples[-1], receive_utc, receive_monotonic_ns)

        for reason, trailing_bytes in reassembler.flush():
            _emit_bad("semg", last_semg_utc, last_semg_mono_ns, reason, trailing_bytes)

    writer_thread = threading.Thread(
        target=_drain_dual, name="sawt-dual-writer", daemon=True
    )
    writer_thread.start()

    def _on_imu(_sender: Any, data: bytearray) -> None:
        raw_queue.put(("imu", utc_now_iso(), time.monotonic_ns(), bytes(data)))

    def _on_semg(_sender: Any, data: bytearray) -> None:
        raw_queue.put(("semg", utc_now_iso(), time.monotonic_ns(), bytes(data)))

    imu_sub = False
    semg_sub = False
    try:
        await imu_client.start_notify(imu_char_uuid, _on_imu)
        imu_sub = True
        await semg_client.start_notify(semg_char_uuid, _on_semg)
        semg_sub = True
        logger.info(
            "Collecting dual IMU (%s, mtu=%s) + sEMG (%s, mtu=%s) into %s",
            imu_device_address or "<unknown>",
            imu_mtu,
            semg_device_address or "<unknown>",
            semg_mtu,
            writer.session_dir,
        )

        waiters: list[asyncio.Task[Any]] = []
        if stop_event is not None:
            waiters.append(asyncio.create_task(stop_event.wait()))
        if disconnected_event is not None:
            waiters.append(asyncio.create_task(disconnected_event.wait()))

        if duration_s is not None:
            if waiters:
                _done, pending = await asyncio.wait(
                    waiters, timeout=duration_s, return_when=asyncio.FIRST_COMPLETED
                )
                for task in pending:
                    task.cancel()
            else:
                await asyncio.sleep(duration_s)
        elif waiters:
            _done, pending = await asyncio.wait(
                waiters, return_when=asyncio.FIRST_COMPLETED
            )
            for task in pending:
                task.cancel()
        else:
            await asyncio.Event().wait()

        if disconnected_event is not None and disconnected_event.is_set():
            logger.warning("A BLE peripheral disconnected; ending dual session cleanly.")
    finally:
        if imu_sub and imu_client.is_connected:
            try:
                await imu_client.stop_notify(imu_char_uuid)
            except Exception as exc:  # noqa: BLE001
                logger.debug("Error stopping IMU notifications: %s", exc)
        if semg_sub and semg_client.is_connected:
            try:
                await semg_client.stop_notify(semg_char_uuid)
            except Exception as exc:  # noqa: BLE001
                logger.debug("Error stopping sEMG notifications: %s", exc)
        raw_queue.put(None)
        await asyncio.to_thread(writer_thread.join)
        writer.close()

    return CollectionSummary(
        session_dir=writer.session_dir,
        csv_path=writer.csv_path,
        metadata_path=writer.metadata_path,
        packets_received=writer.packets_received,
        malformed_packets_dropped=writer.malformed_packets_dropped,
        firmware_version=imu_fw,
        semg_csv_path=writer.semg_csv_path,
        semg_packets_received=writer.semg_packets_received,
        semg_malformed_packets_dropped=writer.semg_malformed_packets_dropped,
        semg_firmware_version=semg_fw,
        bad_packets_path=writer.bad_packets_path,
        imu_mtu=imu_mtu,
        semg_mtu=semg_mtu,
    )


async def collect_dual_session(
    *,
    imu_device_query: str | None,
    semg_device_query: str | None,
    output_dir: Path,
    duration_s: float | None = None,
    scan_timeout: float = 5.0,
    imu_service_uuid: str = DEFAULT_SERVICE_UUID,
    imu_char_uuid: str = DEFAULT_IMU_CHAR_UUID,
    semg_service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
    semg_char_uuid: str = DEFAULT_SEMG_CHAR_UUID,
    stop_event: asyncio.Event | None = None,
    signing_label: SigningLabel | None = None,
    sample_name: str | None = None,
    quality_status: QualityStatus = "valid",
    folder_structure: FolderStructure = "sentence_person_takes",
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
    on_semg_sample: Callable[[SemgSample, str, int], None] | None = None,
    on_semg_frame: Callable[[SemgBt11Frame, str, int], None] | None = None,
    on_semg_malformed: Callable[[str], None] | None = None,
    on_bad_packet: Callable[[BadPacketRecord], None] | None = None,
    on_mtu: Callable[[str, int | None], None] | None = None,
) -> CollectionSummary:
    """Resolve and connect both IMU and SEMG PRO devices, then collect simultaneously."""
    imu_target = await resolve_device(
        imu_device_query, timeout=scan_timeout, service_uuid=imu_service_uuid
    )
    semg_target = await resolve_device(
        semg_device_query, timeout=scan_timeout, service_uuid=semg_service_uuid
    )
    if imu_target.address == semg_target.address:
        raise RuntimeError(
            "IMU and SEMG PRO resolved to the same BLE address. "
            "Select distinct IMU and SEMG PRO devices in the GUI."
        )

    disconnected_event = asyncio.Event()

    def _on_disconnect(_client: BleakClient) -> None:
        disconnected_event.set()

    imu_target_arg = (
        imu_target.ble_device if imu_target.ble_device is not None else imu_target.address
    )
    semg_target_arg = (
        semg_target.ble_device
        if semg_target.ble_device is not None
        else semg_target.address
    )

    async with BleakClient(
        imu_target_arg, disconnected_callback=_on_disconnect
    ) as imu_client, BleakClient(
        semg_target_arg, disconnected_callback=_on_disconnect
    ) as semg_client:
        return await collect_dual_from_clients(
            imu_client,
            semg_client,
            output_dir=output_dir,
            imu_service_uuid=imu_service_uuid,
            imu_char_uuid=imu_char_uuid,
            semg_service_uuid=semg_service_uuid,
            semg_char_uuid=semg_char_uuid,
            imu_device_name=imu_target.name,
            imu_device_address=imu_target.address,
            semg_device_name=semg_target.name,
            semg_device_address=semg_target.address,
            duration_s=duration_s,
            stop_event=stop_event,
            disconnected_event=disconnected_event,
            simulated=False,
            signing_label=signing_label,
            sample_name=sample_name,
            quality_status=quality_status,
            folder_structure=folder_structure,
            on_sample=on_sample,
            on_malformed=on_malformed,
            on_semg_sample=on_semg_sample,
            on_semg_frame=on_semg_frame,
            on_semg_malformed=on_semg_malformed,
            on_bad_packet=on_bad_packet,
            on_mtu=on_mtu,
        )
