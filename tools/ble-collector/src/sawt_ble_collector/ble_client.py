"""Bleak BLE scanning and parallel dual-device (IMU + sEMG) notification collection."""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Sequence
from dataclasses import dataclass
import logging
from pathlib import Path
import time
from typing import Any, Protocol

from bleak import BleakClient, BleakScanner

from sawt_ble_collector.decoders import (
    ImuStreamDecoder,
    SemgBt11StreamDecoder,
)
from sawt_ble_collector.pipeline import (
    CallbackSink,
    DualStreamPipeline,
    PipelineMetrics,
    SessionConfig,
    StreamSink,
)
from sawt_ble_collector.protocol import (
    BadPacketRecord,
    DEFAULT_DEVICE_NAME_PREFIXES,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_DEVICE_NAME_TOKENS,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    FIRMWARE_REVISION_CHAR_UUID,
    IMU_CONTRACT_VERSION,
    ImuSample,
    SemgBt11Frame,
    SemgSample,
)
from sawt_ble_collector.storage import (
    FolderStructure,
    QualityStatus,
    SessionWriter,
    SigningLabel,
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
    imu_contract_version: str = IMU_CONTRACT_VERSION
    imu_frames_received: int = 0
    imu_frames_lost: int = 0
    imu_samples_skipped: int = 0
    imu_samples_lost_in_frames: int = 0
    imu_usable_payload_bytes: int | None = None
    imu_measured_hz: float | None = None
    queue_peak_depth: int = 0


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
    imu_service_uuid: str = DEFAULT_SERVICE_UUID,
    semg_service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
) -> list[DiscoveredDevice]:
    """Scan for nearby Sawt IMU and SEMG PRO BLE peripherals only.

    Results are sorted with IMU matches first, then strongest RSSI.
    """
    discovered = await BleakScanner.discover(timeout=timeout, return_adv=True)
    results: list[DiscoveredDevice] = []
    for device, adv in discovered.values():
        name = device.name or getattr(adv, "local_name", None)
        uuids = tuple(getattr(adv, "service_uuids", None) or ())
        if not (
            is_sawt_device(name, uuids, service_uuid=imu_service_uuid)
            or is_semg_device(name, uuids, service_uuid=semg_service_uuid)
        ):
            continue
        results.append(
            DiscoveredDevice(
                name=name,
                address=device.address,
                rssi=getattr(adv, "rssi", None),
                service_uuids=uuids,
                ble_device=device,
            )
        )

    results.sort(
        key=lambda d: (
            not is_sawt_device(d.name, d.service_uuids, service_uuid=imu_service_uuid),
            -(d.rssi if d.rssi is not None else -999),
            (d.name or "").lower(),
            d.address,
        )
    )
    return results


def _match_target(
    devices: list[DiscoveredDevice],
    query: str | None,
    *,
    label: str,
    matcher: Callable[[DiscoveredDevice], bool],
) -> DiscoveredDevice:
    if query is None:
        matches = [d for d in devices if matcher(d)]
        if not matches:
            raise RuntimeError(
                f"No {label} BLE device found. "
                "Power on the device and click 'Scan Both' in the GUI."
            )
    else:
        q = query.strip().lower()
        matches = [
            d
            for d in devices
            if d.address.lower() == q or (d.name is not None and d.name.lower() == q)
        ]
        if not matches:
            matches = [
                d
                for d in devices
                if q in d.address.lower() or (d.name is not None and q in d.name.lower())
            ]
        if not matches:
            raise RuntimeError(
                f"{label} BLE device '{query}' not found during scan. "
                "Click 'Scan Both' in the GUI to list matching devices."
            )

    if len(matches) > 1:
        candidates = ", ".join(
            f"{d.name or '<unnamed>'} ({d.address})" for d in matches
        )
        raise RuntimeError(
            f"Multiple devices matched {label}: {candidates}. "
            "Select a specific device by BLE address in the GUI."
        )
    return matches[0]


async def resolve_pair(
    imu_query: str | None,
    semg_query: str | None,
    *,
    timeout: float = 5.0,
    imu_service_uuid: str = DEFAULT_SERVICE_UUID,
    semg_service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
) -> tuple[DiscoveredDevice, DiscoveredDevice]:
    """Locate both IMU and SEMG PRO devices in a single BLE scan."""
    devices = await scan_devices(
        timeout=timeout,
        imu_service_uuid=imu_service_uuid,
        semg_service_uuid=semg_service_uuid,
    )
    imu_target = _match_target(
        devices,
        imu_query,
        label="IMU",
        matcher=lambda d: is_sawt_device(
            d.name, d.service_uuids, service_uuid=imu_service_uuid
        ),
    )
    semg_target = _match_target(
        devices,
        semg_query,
        label="SEMG PRO",
        matcher=lambda d: is_semg_device(
            d.name, d.service_uuids, service_uuid=semg_service_uuid
        ),
    )
    if imu_target.address == semg_target.address:
        raise RuntimeError(
            "IMU and SEMG PRO resolved to the same BLE address. "
            "Select distinct IMU and SEMG PRO devices in the GUI."
        )
    return imu_target, semg_target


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


def _verify_notify_characteristic(
    client: BleGattClient,
    *,
    service_uuid: str,
    char_uuid: str,
) -> None:
    """Ensure the expected BLE service and notify-capable characteristic exist."""
    if client.services.get_service(service_uuid) is None:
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
    return mtu if isinstance(mtu, int) and mtu > 0 else None


async def collect_dual_from_clients(
    imu_client: BleGattClient,
    semg_client: BleGattClient,
    *,
    output_dir: Path | None = None,
    config: SessionConfig | None = None,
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
    sinks: Sequence[StreamSink] = (),
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
    on_semg_sample: Callable[[SemgSample, str, int], None] | None = None,
    on_semg_frame: Callable[[SemgBt11Frame, str, int], None] | None = None,
    on_semg_malformed: Callable[[str], None] | None = None,
    on_bad_packet: Callable[[BadPacketRecord], None] | None = None,
    on_mtu: Callable[[str, int | None], None] | None = None,
    on_metrics: Callable[[PipelineMetrics], None] | None = None,
) -> CollectionSummary:
    """Subscribe to both IMU and 8-channel sEMG notifications in parallel.

    Transport callbacks only capture ``time.monotonic_ns()`` and enqueue raw
    bytes into :class:`DualStreamPipeline`, which writes lossless raw captures,
    decodes frames, aligns clocks, writes CSVs, and fans out to sinks.
    """
    if config is not None:
        cfg = config
    else:
        if output_dir is None:
            raise ValueError("Either output_dir or config must be provided")
        cfg = SessionConfig(
            output_dir=output_dir,
            imu_service_uuid=imu_service_uuid,
            imu_char_uuid=imu_char_uuid,
            semg_service_uuid=semg_service_uuid,
            semg_char_uuid=semg_char_uuid,
            duration_s=duration_s,
            simulated=simulated,
            signing_label=signing_label,
            sample_name=sample_name,
            quality_status=quality_status,
            folder_structure=folder_structure,
        )

    if cfg.duration_s is not None and cfg.duration_s <= 0:
        raise ValueError("duration_s must be positive when specified")

    _verify_notify_characteristic(
        imu_client,
        service_uuid=cfg.imu_service_uuid,
        char_uuid=cfg.imu_char_uuid,
    )
    _verify_notify_characteristic(
        semg_client,
        service_uuid=cfg.semg_service_uuid,
        char_uuid=cfg.semg_char_uuid,
    )

    imu_fw, semg_fw = await asyncio.gather(
        _try_read_firmware_version(imu_client),
        _try_read_firmware_version(semg_client),
    )
    imu_mtu = _try_read_mtu_size(imu_client)
    semg_mtu = _try_read_mtu_size(semg_client)
    if on_mtu is not None:
        on_mtu("imu", imu_mtu)
        on_mtu("semg", semg_mtu)

    writer = SessionWriter(
        cfg.output_dir,
        service_uuid=cfg.imu_service_uuid,
        characteristic_uuid=cfg.imu_char_uuid,
        device_name=imu_device_name,
        device_address=imu_device_address,
        firmware_version=imu_fw,
        contract_version=IMU_CONTRACT_VERSION,
        simulated=cfg.simulated,
        signing_label=cfg.signing_label,
        sample_name=cfg.sample_name,
        quality_status=cfg.quality_status,
        folder_structure=cfg.folder_structure,
        enable_semg=True,
        semg_service_uuid=cfg.semg_service_uuid,
        semg_characteristic_uuid=cfg.semg_char_uuid,
        semg_device_name=semg_device_name,
        semg_device_address=semg_device_address,
        semg_firmware_version=semg_fw,
        mtu_size=imu_mtu,
        semg_mtu_size=semg_mtu,
    )

    all_sinks: list[StreamSink] = list(sinks)
    if any(
        cb is not None
        for cb in (
            on_sample,
            on_malformed,
            on_semg_sample,
            on_semg_frame,
            on_semg_malformed,
            on_bad_packet,
            on_metrics,
        )
    ):
        all_sinks.append(
            CallbackSink(
                on_sample=on_sample,
                on_malformed=on_malformed,
                on_semg_sample=on_semg_sample,
                on_semg_frame=on_semg_frame,
                on_semg_malformed=on_semg_malformed,
                on_bad_packet=on_bad_packet,
                on_metrics=on_metrics,
            )
        )

    imu_decoder = ImuStreamDecoder()
    semg_decoder = SemgBt11StreamDecoder(timestamp_anchor=cfg.bt11_timestamp_anchor)

    pipeline = DualStreamPipeline(
        writer,
        imu_decoder=imu_decoder,
        semg_decoder=semg_decoder,
        sinks=all_sinks,
    )
    pipeline.start()

    def _on_imu(_sender: Any, data: bytearray) -> None:
        pipeline.enqueue("imu", time.monotonic_ns(), bytes(data))

    def _on_semg(_sender: Any, data: bytearray) -> None:
        pipeline.enqueue("semg", time.monotonic_ns(), bytes(data))

    imu_sub = False
    semg_sub = False
    try:
        imu_res, semg_res = await asyncio.gather(
            imu_client.start_notify(cfg.imu_char_uuid, _on_imu),
            semg_client.start_notify(cfg.semg_char_uuid, _on_semg),
            return_exceptions=True,
        )
        imu_sub = not isinstance(imu_res, BaseException)
        semg_sub = not isinstance(semg_res, BaseException)
        if isinstance(imu_res, BaseException):
            raise imu_res
        if isinstance(semg_res, BaseException):
            raise semg_res

        logger.info(
            "Collecting dual IMU (%s, %s, mtu=%s) + sEMG (%s, mtu=%s) into %s",
            imu_device_address or "<unknown>",
            IMU_CONTRACT_VERSION,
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

        if cfg.duration_s is not None:
            if waiters:
                _done, pending = await asyncio.wait(
                    waiters, timeout=cfg.duration_s, return_when=asyncio.FIRST_COMPLETED
                )
                for task in pending:
                    task.cancel()
            else:
                await asyncio.sleep(cfg.duration_s)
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
        stop_coros = []
        if imu_sub and imu_client.is_connected:
            stop_coros.append(imu_client.stop_notify(cfg.imu_char_uuid))
        if semg_sub and semg_client.is_connected:
            stop_coros.append(semg_client.stop_notify(cfg.semg_char_uuid))
        if stop_coros:
            results = await asyncio.gather(*stop_coros, return_exceptions=True)
            for res in results:
                if isinstance(res, BaseException):
                    logger.debug("Error stopping notifications: %s", res)
        await asyncio.to_thread(pipeline.stop_and_join)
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
        imu_contract_version=IMU_CONTRACT_VERSION,
        imu_frames_received=writer.imu_frames_received,
        imu_frames_lost=writer.imu_frames_lost,
        imu_samples_skipped=writer.imu_samples_skipped,
        imu_samples_lost_in_frames=writer.imu_samples_lost_in_frames,
        imu_usable_payload_bytes=writer.imu_usable_payload_bytes,
        imu_measured_hz=writer.imu_measured_hz,
        queue_peak_depth=writer.queue_peak_depth,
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
    on_metrics: Callable[[PipelineMetrics], None] | None = None,
) -> CollectionSummary:
    """Resolve both devices in one scan, connect in parallel, and collect simultaneously."""
    imu_target, semg_target = await resolve_pair(
        imu_device_query,
        semg_device_query,
        timeout=scan_timeout,
        imu_service_uuid=imu_service_uuid,
        semg_service_uuid=semg_service_uuid,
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

    imu_client = BleakClient(imu_target_arg, disconnected_callback=_on_disconnect)
    semg_client = BleakClient(semg_target_arg, disconnected_callback=_on_disconnect)
    imu_res, semg_res = await asyncio.gather(
        imu_client.connect(),
        semg_client.connect(),
        return_exceptions=True,
    )
    try:
        if isinstance(imu_res, BaseException):
            raise imu_res
        if isinstance(semg_res, BaseException):
            raise semg_res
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
            on_metrics=on_metrics,
        )
    finally:
        disconnect_coros = []
        if imu_client.is_connected:
            disconnect_coros.append(imu_client.disconnect())
        if semg_client.is_connected:
            disconnect_coros.append(semg_client.disconnect())
        if disconnect_coros:
            await asyncio.gather(*disconnect_coros, return_exceptions=True)
