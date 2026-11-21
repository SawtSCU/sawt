"""Bleak BLE scanning, device selection, and IMU notification collection."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from dataclasses import dataclass
import logging
from pathlib import Path
import time
from typing import Any, Protocol

from bleak import BleakClient, BleakScanner

from sawt_ble_collector.protocol import (
    DEFAULT_DEVICE_NAME_PREFIXES,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    FIRMWARE_REVISION_CHAR_UUID,
    ImuSample,
    PacketDecodeError,
    decode_imu_packet,
)
from sawt_ble_collector.storage import (
    OrganizeBy,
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
                "Power on the armband or run 'sawt-ble-collector scan --all'."
            )
        if len(matches) > 1:
            candidates = ", ".join(
                f"{d.name or '<unnamed>'} ({d.address})" for d in matches
            )
            raise RuntimeError(
                f"Multiple matching BLE devices found: {candidates}. "
                "Re-run with --device <address-or-name>."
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
            "Run 'sawt-ble-collector scan --all' to list nearby devices."
        )
    if len(matches) > 1:
        candidates = ", ".join(
            f"{d.name or '<unnamed>'} ({d.address})" for d in matches
        )
        raise RuntimeError(
            f"Multiple devices matched '{device_query}': {candidates}. "
            "Select a specific device by BLE address with --device <address>."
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
    organize_by: OrganizeBy = "flat",
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
) -> CollectionSummary:
    """Subscribe to IMU notifications on an already-connected GATT client.

    Decodes each 12-byte packet, logs malformed lengths with a warning and
    continues collecting, and always stops notifications and finalizes session
    files on normal exit, duration timeout, disconnect, or cancellation.
    """
    if duration_s is not None and duration_s <= 0:
        raise ValueError("duration_s must be positive when specified")

    _verify_imu_characteristic(
        client, service_uuid=service_uuid, char_uuid=char_uuid
    )
    firmware_version = await _try_read_firmware_version(client)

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
        organize_by=organize_by,
    )

    def _on_notification(_sender: Any, data: bytearray) -> None:
        # Capture host receive time immediately on callback entry.
        receive_utc = utc_now_iso()
        receive_monotonic_ns = time.monotonic_ns()
        try:
            sample = decode_imu_packet(data)
        except PacketDecodeError as exc:
            writer.record_malformed_packet()
            logger.warning("Dropping malformed BLE packet: %s", exc)
            if on_malformed is not None:
                on_malformed(str(exc))
            return

        writer.write_sample(
            sample,
            host_receive_utc=receive_utc,
            host_receive_monotonic_ns=receive_monotonic_ns,
        )
        if on_sample is not None:
            on_sample(sample, receive_utc, receive_monotonic_ns)

    subscribed = False
    try:
        await client.start_notify(char_uuid, _on_notification)
        subscribed = True
        logger.info(
            "Collecting IMU notifications from %s (%s) into %s",
            device_name or "<unnamed>",
            device_address or "<unknown>",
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
        writer.close()

    return CollectionSummary(
        session_dir=writer.session_dir,
        csv_path=writer.csv_path,
        metadata_path=writer.metadata_path,
        packets_received=writer.packets_received,
        malformed_packets_dropped=writer.malformed_packets_dropped,
        firmware_version=firmware_version,
    )


async def collect_session(
    *,
    device_query: str | None,
    output_dir: Path,
    duration_s: float | None = None,
    scan_timeout: float = 5.0,
    service_uuid: str = DEFAULT_SERVICE_UUID,
    char_uuid: str = DEFAULT_IMU_CHAR_UUID,
    stop_event: asyncio.Event | None = None,
    signing_label: SigningLabel | None = None,
    sample_name: str | None = None,
    organize_by: OrganizeBy = "flat",
    on_sample: Callable[[ImuSample, str, int], None] | None = None,
    on_malformed: Callable[[str], None] | None = None,
) -> CollectionSummary:
    """Resolve a real BLE device, connect via BleakClient, and collect a session."""
    target = await resolve_device(
        device_query, timeout=scan_timeout, service_uuid=service_uuid
    )
    disconnected_event = asyncio.Event()

    def _on_disconnect(_client: BleakClient) -> None:
        disconnected_event.set()

    client_target = target.ble_device if target.ble_device is not None else target.address
    async with BleakClient(
        client_target, disconnected_callback=_on_disconnect
    ) as client:
        return await collect_from_client(
            client,
            output_dir=output_dir,
            service_uuid=service_uuid,
            char_uuid=char_uuid,
            device_name=target.name,
            device_address=target.address,
            duration_s=duration_s,
            stop_event=stop_event,
            disconnected_event=disconnected_event,
            simulated=False,
            signing_label=signing_label,
            sample_name=sample_name,
            organize_by=organize_by,
            on_sample=on_sample,
            on_malformed=on_malformed,
        )
