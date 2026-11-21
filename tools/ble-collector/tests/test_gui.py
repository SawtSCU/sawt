"""Tests for GUI helpers, live callbacks, and Tkinter state updates."""

from __future__ import annotations

import asyncio
from pathlib import Path
import tkinter as tk

import pytest

from sawt_ble_collector.ble_client import DiscoveredDevice, collect_from_client
from sawt_ble_collector.gui import SawtCollectorApp, UiMessage, format_device_label
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
)
from sawt_ble_collector.simulator import SimulatedXiaoImuGattServer


def test_format_device_label() -> None:
    dev = DiscoveredDevice(
        name="XIAO-IMU",
        address="AA:BB:CC:DD:EE:FF",
        rssi=-52,
        service_uuids=(DEFAULT_SERVICE_UUID,),
    )
    assert format_device_label(dev) == "XIAO-IMU (AA:BB:CC:DD:EE:FF) [-52 dBm]"

    unnamed = DiscoveredDevice(
        name=None,
        address="00:00:00:00:00:00",
        rssi=None,
        service_uuids=(),
    )
    assert format_device_label(unnamed) == "<unnamed> (00:00:00:00:00:00) [N/A]"


def test_collect_from_client_invokes_live_callbacks(tmp_path: Path) -> None:
    samples: list[tuple[ImuSample, str, int]] = []
    malformed: list[str] = []

    async def _run() -> None:
        async with SimulatedXiaoImuGattServer(
            interval_s=0.015,
            malformed_every_n=2,
            malformed_payload=b"\x01\x02",
        ) as server:
            await collect_from_client(
                server,
                output_dir=tmp_path,
                service_uuid=DEFAULT_SERVICE_UUID,
                char_uuid=DEFAULT_IMU_CHAR_UUID,
                device_name=server.name,
                device_address=server.address,
                duration_s=0.12,
                simulated=True,
                on_sample=lambda s, u, m: samples.append((s, u, m)),
                on_malformed=lambda reason: malformed.append(reason),
            )

    asyncio.run(_run())
    assert len(samples) >= 2
    assert len(malformed) >= 2


def test_gui_app_state_transitions() -> None:
    try:
        root = tk.Tk()
    except tk.TclError as exc:
        pytest.skip(f"Tkinter display not available: {exc}")

    root.withdraw()
    try:
        app = SawtCollectorApp(root)
        dev = DiscoveredDevice(
            name="XIAO-IMU",
            address="00:00:00:00:00:00",
            rssi=-45,
            service_uuids=(DEFAULT_SERVICE_UUID,),
        )
        app.handle_ui_message(UiMessage("scan_done", [dev]))
        assert app.device_var.get() == format_device_label(dev)
        assert app.status_var.get() == "Idle"

        sample = ImuSample(1000, -500, 0, 125, -10, 0)
        app.handle_ui_message(
            UiMessage("sample", (sample, "2026-11-21T10:00:00.000000Z"))
        )
        assert app.packets_var.get() == "1"
        assert "+1.000 g (1000 mg)" in app.accel_x_var.get()
        assert "+12.5 dps" in app.gyro_x_var.get()

        app.handle_ui_message(UiMessage("malformed", "Expected 12-byte IMU payload"))
        assert app.malformed_var.get() == "1"
    finally:
        root.destroy()
