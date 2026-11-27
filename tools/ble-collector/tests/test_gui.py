"""Tests for GUI helpers, live callbacks, and Tkinter state updates."""

from __future__ import annotations

import asyncio
from pathlib import Path
import tkinter as tk

import pytest

from sawt_ble_collector.ble_client import (
    DiscoveredDevice,
    collect_from_client,
    is_sawt_device,
    is_semg_device,
    scan_devices,
    scan_semg_devices,
)
from sawt_ble_collector.gui import SawtCollectorApp, UiMessage, format_device_label
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
    SemgSample,
)
from sawt_ble_collector.simulator import SimulatedXiaoImuGattServer


def test_format_device_label() -> None:
    dev = DiscoveredDevice(
        name="XIAO-IMU",
        address="AA:BB:CC:DD:EE:FF",
        rssi=-52,
        service_uuids=(DEFAULT_SERVICE_UUID,),
    )
    assert format_device_label(dev) == "★ XIAO-IMU (AA:BB:CC:DD:EE:FF) [-52 dBm]"

    other = DiscoveredDevice(
        name="MySensor",
        address="11:22:33:44:55:66",
        rssi=-60,
        service_uuids=(),
    )
    assert format_device_label(other) == "MySensor (11:22:33:44:55:66) [-60 dBm]"

    unnamed = DiscoveredDevice(
        name=None,
        address="00:00:00:00:00:00",
        rssi=None,
        service_uuids=(),
    )
    assert format_device_label(unnamed) == "Unnamed (00:00:00:00:00:00) [N/A]"


def test_generic_device_discovery_sorting_and_filtering(monkeypatch) -> None:
    class _FakeDev:
        def __init__(self, name, address):
            self.name = name
            self.address = address

    class _FakeAdv:
        def __init__(self, local_name, rssi, service_uuids):
            self.local_name = local_name
            self.rssi = rssi
            self.service_uuids = service_uuids

    fake_results = {
        "1": (_FakeDev(None, "00:00:00:00:00:01"), _FakeAdv(None, -40, [])),
        "2": (_FakeDev("OtherWatch", "00:00:00:00:00:02"), _FakeAdv(None, -55, [])),
        "3": (_FakeDev("Custom-IMU-Node", "00:00:00:00:00:03"), _FakeAdv(None, -70, [])),
        "4": (_FakeDev("CloserPhone", "00:00:00:00:00:04"), _FakeAdv(None, -45, [])),
    }

    async def _fake_discover(timeout=5.0, return_adv=True):
        _ = (timeout, return_adv)
        return fake_results

    monkeypatch.setattr(
        "sawt_ble_collector.ble_client.BleakScanner.discover",
        _fake_discover,
    )

    assert is_sawt_device("Custom-IMU-Node", ())
    assert not is_sawt_device("OtherWatch", ())
    assert is_semg_device("SEMG-PRO-Band", ())
    assert not is_semg_device("OtherWatch", ())

    semg_only = asyncio.run(
        scan_semg_devices(
            service_uuid=DEFAULT_SEMG_SERVICE_UUID,
            include_all=True,
            hide_unnamed=True,
        )
    )
    assert len(semg_only) == 3

    all_sorted = asyncio.run(scan_devices(include_all=True, hide_unnamed=False))
    assert [d.address for d in all_sorted] == [
        "00:00:00:00:00:03",  # Sawt/IMU match first
        "00:00:00:00:00:04",  # Named, stronger RSSI (-45)
        "00:00:00:00:00:02",  # Named, weaker RSSI (-55)
        "00:00:00:00:00:01",  # Unnamed last
    ]

    named_only = asyncio.run(scan_devices(include_all=True, hide_unnamed=True))
    assert [d.address for d in named_only] == [
        "00:00:00:00:00:03",
        "00:00:00:00:00:04",
        "00:00:00:00:00:02",
    ]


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

        semg_win = app.open_semg_window()
        app.handle_ui_message(
            UiMessage(
                "semg_sample",
                (
                    SemgSample(channels=(10, -20, 30, -40, 50, -60, 70, -80)),
                    "2026-11-21T10:00:01.000000Z",
                ),
            )
        )
        assert app.semg_packets_var.get() == "1"
        assert app.semg_channel_vars[0].get() == "+10"
        assert app.semg_channel_vars[7].get() == "-80"
        semg_win.close()

        app.person_id_var.set("2")
        app.sentence_id_var.set("esl-003")
        app.sentence_text_var.set("شكراً")
        app.gloss_var.set("THANKS")
        app.take_var.set("2")
        label = app.current_signing_label()
        assert label is not None
        assert label.participant_code == "P02"
        assert label.sentence_id == "esl-003"
        assert label.sentence_text == "شكراً"
        assert label.gloss == "THANKS"
        assert label.take == 2
    finally:
        root.destroy()


def test_gui_keep_and_discard_buttons_update_metadata_and_index(tmp_path: Path) -> None:
    try:
        root = tk.Tk()
    except tk.TclError as exc:
        pytest.skip(f"Tkinter display not available: {exc}")

    root.withdraw()
    try:
        from sawt_ble_collector.ble_client import CollectionSummary
        from sawt_ble_collector.storage import SessionWriter, SigningLabel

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
            quality_status="pending",
        ) as w:
            sdir = w.session_dir
            cpath = w.csv_path
            mpath = w.metadata_path

        app = SawtCollectorApp(root)
        app.output_dir_var.set(str(tmp_path))
        app.handle_ui_message(
            UiMessage(
                "record_done",
                CollectionSummary(
                    session_dir=sdir,
                    csv_path=cpath,
                    metadata_path=mpath,
                    packets_received=5,
                    malformed_packets_dropped=0,
                    firmware_version=None,
                ),
            )
        )
        assert app.last_quality_var.get() == "REVIEW: PENDING"
        assert str(app.keep_btn.cget("state")) == "normal"
        assert str(app.discard_btn.cget("state")) == "normal"

        app._mark_last_quality("discarded")
        assert app.last_quality_var.get() == "DISCARDED"
        import json

        meta = json.loads(mpath.read_text(encoding="utf-8"))
        assert meta["quality_status"] == "discarded"

        app._mark_last_quality("valid")
        assert app.last_quality_var.get() == "SAVED: VALID"
        meta = json.loads(mpath.read_text(encoding="utf-8"))
        assert meta["quality_status"] == "valid"
    finally:
        root.destroy()
