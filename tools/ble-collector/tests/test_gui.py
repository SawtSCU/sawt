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
    SEMG_BT11_PAYLOAD_LENGTH,
    SemgBt11Frame,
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
        assert not hasattr(app, "duration_entry")
        assert not hasattr(app, "duration_var")
        assert not hasattr(app, "open_semg_btn")
        assert not hasattr(app, "open_semg_window")
        assert not hasattr(app, "all_check")
        assert not hasattr(app, "hide_unnamed_check")
        assert not hasattr(app, "sample_name_entry")
        assert not hasattr(app, "sample_name_var")
        assert not hasattr(app, "attach_label_btn")
        assert app._selected_folder_structure() == "sentence_person_takes"
        app.folder_structure_var.set("Person > Sentence > Takes")
        assert app._selected_folder_structure() == "person_sentence_takes"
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

        bt11_frame = SemgBt11Frame(
            length=SEMG_BT11_PAYLOAD_LENGTH,
            timestamp_ms=153016,
            accel_xyz=(1, 111, 121),
            gyro_xyz=(127, 127, 127),
            angles_pry=(205, 71, 10),
            samples=tuple(
                SemgSample(channels=(120, 121, 125, 121, 125, 134, 130, 122))
                for _ in range(10)
            ),
            battery_level=82,
        )
        app.handle_ui_message(
            UiMessage("semg_frame", (bt11_frame, "2026-11-21T10:00:02.000000Z"))
        )
        assert app.semg_packets_var.get() == "11"
        assert app.semg_timestamp_var.get() == "153016"
        assert app.semg_accel_var.get() == "1, 111, 121"
        assert app.semg_gyro_var.get() == "127, 127, 127"
        assert app.semg_angles_var.get() == "205, 71, 10"
        assert app.semg_battery_var.get() == "82%"
        assert app.semg_channel_vars[0].get() == "120"
        assert app.semg_channel_vars[5].get() == "134"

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
        assert not hasattr(app, "duration_entry")
        assert not hasattr(app, "duration_var")
        assert not hasattr(app, "open_semg_btn")
        assert not hasattr(app, "open_semg_window")
        assert not hasattr(app, "all_check")
        assert not hasattr(app, "hide_unnamed_check")
        assert not hasattr(app, "sample_name_entry")
        assert not hasattr(app, "sample_name_var")
        assert not hasattr(app, "attach_label_btn")
        assert app._selected_folder_structure() == "sentence_person_takes"
        app.folder_structure_var.set("Person > Sentence > Takes")
        assert app._selected_folder_structure() == "person_sentence_takes"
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

        # Person Profiles window saves to persons.csv and updates Person #
        win = app.open_profiles_window()
        win.person_num_var.set("3")
        win.name_var.set("Sara")
        win.gender_var.set("Female")
        win.height_var.set("165")
        win.size_var.set("Small")
        win.age_var.set("22")
        saved = win.save_profile()
        assert saved is not None
        assert saved.participant_code == "P03"
        assert app.person_id_var.get() == "3"
        assert (tmp_path / "persons.csv").is_file()
        win.close()
        import json

        meta = json.loads(mpath.read_text(encoding="utf-8"))
        assert meta["quality_status"] == "discarded"

        app._mark_last_quality("valid")
        assert app.last_quality_var.get() == "SAVED: VALID"
        meta = json.loads(mpath.read_text(encoding="utf-8"))
        assert meta["quality_status"] == "valid"
    finally:
        root.destroy()


def test_gui_bad_packets_viewer_mtu_and_coalesced_snapshots() -> None:
    try:
        root = tk.Tk()
    except tk.TclError as exc:
        pytest.skip(f"Tkinter display not available: {exc}")

    root.withdraw()
    try:
        import time
        from sawt_ble_collector.protocol import BadPacketRecord

        app = SawtCollectorApp(root)
        app.handle_ui_message(UiMessage("mtu", ("imu", 247)))
        app.handle_ui_message(UiMessage("mtu", ("semg", 23)))
        assert app.imu_mtu_var.get() == "247"
        assert app.semg_mtu_var.get() == "23"

        bad_imu = BadPacketRecord(
            device="imu",
            host_receive_utc="2026-12-18T10:00:00Z",
            host_receive_monotonic_ns=1_000_000,
            length=5,
            reason="Expected a non-empty multiple of 12-byte IMU payload, received 5 bytes",
            raw_hex="de ad be ef 00",
        )
        bad_semg = BadPacketRecord(
            device="semg",
            host_receive_utc="2026-12-18T10:00:01Z",
            host_receive_monotonic_ns=2_000_000,
            length=98,
            reason="Invalid BT-11 sEMG length byte: expected 0x5f, got 0x5e",
            raw_hex="aa aa 5e 00",
        )
        app.handle_ui_message(UiMessage("bad_packet", bad_imu))
        app.handle_ui_message(UiMessage("bad_packet", bad_semg))
        assert app.malformed_var.get() == "1"
        assert app.semg_malformed_var.get() == "1"

        app.open_bad_packets_window("all")
        win = app._bad_packets_window
        assert win is not None
        assert len(win.tree.get_children()) == 2
        win.set_filter("imu")
        assert len(win.tree.get_children()) == 1
        win.set_filter("semg")
        assert len(win.tree.get_children()) == 1
        win.close()

        # Coalesced snapshot updates rate and latest sample
        now_ns = time.monotonic_ns()
        with app._telemetry_lock:
            app._live_imu_count = 5
            app._imu_rate_window.append((now_ns, 5))
            app._pending_imu_sample = (
                ImuSample(1000, 0, 0, 100, 0, 0),
                "2026-12-18T10:00:02Z",
            )
            app._telemetry_dirty = True
        app._flush_live_snapshots()
        assert app.packets_var.get() == "5"
        assert app.imu_rate_var.get() == "5.0 Hz"

        # Collection activity log records MTU & clear button works
        assert not hasattr(app, "load_model_btn")
        assert not hasattr(app, "sign_var")
        log_contents = app.log_text.get("1.0", tk.END)
        assert "IMU connected (MTU=247)." in log_contents
        assert "SEMG connected (MTU=23)." in log_contents
        app._clear_log()
        assert app.log_text.get("1.0", tk.END).strip() == ""
    finally:
        root.destroy()
