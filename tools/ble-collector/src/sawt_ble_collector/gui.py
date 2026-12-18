"""Built-in Tkinter desktop GUI for the Sawt PC BLE data collector.

Provides a zero-dependency interface to scan for Sawt / XIAO-IMU devices (or
use the built-in GATT simulator), start/stop recordings, monitor live 6-axis
IMU readings, and inspect session output paths. With the optional ESL model
package installed (tools/esl-model), section 4 recognises signs live while
recording (see inference.py).
"""

from __future__ import annotations

import asyncio
from collections import deque
from dataclasses import dataclass
import os
from pathlib import Path
import queue
import shutil
import tempfile
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox, scrolledtext, ttk
from typing import Any

from sawt_ble_collector.ble_client import (
    CollectionSummary,
    DiscoveredDevice,
    collect_dual_from_clients,
    collect_dual_session,
    is_sawt_device,
    is_semg_device,
    scan_devices,
)
from sawt_ble_collector.protocol import (
    BadPacketRecord,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
    SEMG_CHANNEL_COUNT,
    SemgBt11Frame,
    SemgSample,
)
from sawt_ble_collector.inference import ENV_MODEL_PATH, LiveInference, esl_import_error
from sawt_ble_collector.prompts import PromptSentence, load_prompt_list
from sawt_ble_collector.simulator import (
    SIMULATED_DEVICE_ADDRESS,
    SIMULATED_DEVICE_NAME,
    SIMULATED_SEMG_DEVICE_ADDRESS,
    SIMULATED_SEMG_DEVICE_NAME,
    SimulatedSemgProGattServer,
    SimulatedXiaoImuGattServer,
)
from sawt_ble_collector.storage import (
    FOLDER_STRUCTURE_LABELS,
    FolderStructure,
    PERSONS_FILENAME,
    PERSON_GENDERS,
    PERSON_SIZE_CATEGORIES,
    PersonProfile,
    QualityStatus,
    SigningLabel,
    load_person_profiles,
    next_person_number,
    next_take_number,
    update_session_quality,
    upsert_person_profile,
)


@dataclass(frozen=True, slots=True)
class UiMessage:
    """Thread-safe message passed from background asyncio tasks to the Tk UI."""

    kind: str
    payload: Any = None


def format_device_label(
    device: DiscoveredDevice,
    *,
    service_uuid: str = DEFAULT_SERVICE_UUID,
    semg_mode: bool = False,
) -> str:
    """Format a DiscoveredDevice for display in the GUI device selector."""
    name = device.name.strip() if device.name and device.name.strip() else "Unnamed"
    rssi = f"{device.rssi} dBm" if device.rssi is not None else "N/A"
    matched = (
        is_semg_device(device.name, device.service_uuids, service_uuid=service_uuid)
        if semg_mode
        else is_sawt_device(device.name, device.service_uuids, service_uuid=service_uuid)
    )
    prefix = "★ " if matched else ""
    return f"{prefix}{name} ({device.address}) [{rssi}]"


def _semg_bar_value(val: int) -> int:
    """Map either 0..255 BT-11 counts (midpoint ~125) or signed int16 to 0..2000."""
    if 0 <= val <= 255:
        return min(2000, abs(val - 125) * 30)
    return min(2000, abs(val))


def _compute_window_hz(window: deque[tuple[int, int]], now_ns: int) -> float:
    """Compute samples/sec over a trailing 1-second monotonic_ns window."""
    cutoff = now_ns - 1_000_000_000
    while window and window[0][0] < cutoff:
        window.popleft()
    if not window:
        return 0.0
    return float(sum(count for _, count in window))


class BadPacketsWindow:
    """Live inspector window for malformed/discarded IMU and sEMG BLE packets."""

    def __init__(self, app: SawtCollectorApp, initial_filter: str = "all") -> None:
        self.app = app
        self.win = tk.Toplevel(app.root)
        self.win.title("Bad Packets Inspector (IMU & sEMG)")
        self.win.minsize(780, 440)
        self.win.protocol("WM_DELETE_WINDOW", self.close)

        outer = ttk.Frame(self.win, padding=10)
        outer.pack(fill=tk.BOTH, expand=True)

        top = ttk.Frame(outer)
        top.pack(fill=tk.X, pady=(0, 8))
        ttk.Label(top, text="Device filter:").pack(side=tk.LEFT)
        self.filter_var = tk.StringVar(value=initial_filter)
        for label, value in (("All", "all"), ("IMU", "imu"), ("sEMG", "semg")):
            ttk.Radiobutton(
                top,
                text=label,
                value=value,
                variable=self.filter_var,
                command=self.refresh,
            ).pack(side=tk.LEFT, padx=(6, 4))

        self.summary_var = tk.StringVar(value="0 bad packets shown")
        ttk.Label(top, textvariable=self.summary_var).pack(side=tk.LEFT, padx=(16, 0))
        ttk.Button(top, text="Clear", command=self._clear).pack(side=tk.RIGHT)

        table_frame = ttk.Frame(outer)
        table_frame.pack(fill=tk.BOTH, expand=True, pady=(0, 8))
        cols = ("utc", "device", "length", "reason", "hex")
        self.tree = ttk.Treeview(
            table_frame, columns=cols, show="headings", height=12
        )
        for col, heading, width in (
            ("utc", "UTC Time", 165),
            ("device", "Device", 60),
            ("length", "Bytes", 55),
            ("reason", "Reason", 250),
            ("hex", "Raw Hex Preview", 220),
        ):
            self.tree.heading(col, text=heading)
            self.tree.column(col, width=width, anchor=tk.W)
        scroll = ttk.Scrollbar(table_frame, orient=tk.VERTICAL, command=self.tree.yview)
        self.tree.configure(yscrollcommand=scroll.set)
        self.tree.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        scroll.pack(side=tk.RIGHT, fill=tk.Y)
        self.tree.bind("<<TreeviewSelect>>", self._on_select)

        ttk.Label(outer, text="Selected packet full hex:").pack(anchor=tk.W)
        self.detail_text = scrolledtext.ScrolledText(
            outer, height=4, state=tk.DISABLED, wrap=tk.WORD
        )
        self.detail_text.pack(fill=tk.X, pady=(4, 0))

        self._row_records: dict[str, BadPacketRecord] = {}
        self.refresh()

    def set_filter(self, device_filter: str) -> None:
        self.filter_var.set(device_filter)
        self.refresh()

    def _matches_filter(self, record: BadPacketRecord) -> bool:
        flt = self.filter_var.get()
        return flt == "all" or record.device == flt

    def _insert_record(self, record: BadPacketRecord) -> None:
        hex_preview = (
            record.raw_hex if len(record.raw_hex) <= 48 else record.raw_hex[:48] + " ..."
        )
        iid = self.tree.insert(
            "",
            tk.END,
            values=(
                record.host_receive_utc,
                record.device.upper(),
                record.length,
                record.reason,
                hex_preview,
            ),
        )
        self._row_records[iid] = record

    def refresh(self) -> None:
        for item in self.tree.get_children():
            self.tree.delete(item)
        self._row_records.clear()
        for record in self.app._bad_packets:
            if self._matches_filter(record):
                self._insert_record(record)
        self.summary_var.set(
            f"{len(self._row_records)} shown (buffer: {len(self.app._bad_packets)})"
        )

    def append_record(self, record: BadPacketRecord) -> None:
        if not self.win.winfo_exists():
            return
        if self._matches_filter(record):
            self._insert_record(record)
            children = self.tree.get_children()
            if len(children) > self.app._bad_packets.maxlen:  # type: ignore[operator]
                oldest = children[0]
                self.tree.delete(oldest)
                self._row_records.pop(oldest, None)
            if children:
                self.tree.see(children[-1])
        self.summary_var.set(
            f"{len(self._row_records)} shown (buffer: {len(self.app._bad_packets)})"
        )

    def _on_select(self, _event: Any = None) -> None:
        sel = self.tree.selection()
        if not sel:
            return
        record = self._row_records.get(sel[0])
        if record is None:
            return
        detail = (
            f"[{record.host_receive_utc}] {record.device.upper()} ({record.length} bytes) — "
            f"{record.reason}\n{record.raw_hex}"
        )
        self.detail_text.configure(state=tk.NORMAL)
        self.detail_text.delete("1.0", tk.END)
        self.detail_text.insert(tk.END, detail)
        self.detail_text.configure(state=tk.DISABLED)

    def _clear(self) -> None:
        self.app._bad_packets.clear()
        self.refresh()
        self.detail_text.configure(state=tk.NORMAL)
        self.detail_text.delete("1.0", tk.END)
        self.detail_text.configure(state=tk.DISABLED)

    def close(self) -> None:
        self.app._bad_packets_window = None
        if self.win.winfo_exists():
            self.win.destroy()


class PersonProfilesWindow:
    """Window for viewing, adding, and selecting participant profiles in persons.csv."""

    def __init__(self, app: SawtCollectorApp) -> None:
        self.app = app
        self.win = tk.Toplevel(app.root)
        self.win.title("Person Profiles")
        self.win.minsize(640, 420)
        self.win.protocol("WM_DELETE_WINDOW", self.close)

        outer = ttk.Frame(self.win, padding=12)
        outer.pack(fill=tk.BOTH, expand=True)

        self.db_path_var = tk.StringVar(
            value=f"Database: {self._output_root() / PERSONS_FILENAME}"
        )
        ttk.Label(outer, textvariable=self.db_path_var, foreground="#555555").pack(
            fill=tk.X, pady=(0, 8)
        )

        # Existing profiles table
        table_frame = ttk.LabelFrame(outer, text="Saved Profiles", padding=8)
        table_frame.pack(fill=tk.BOTH, expand=True, pady=(0, 8))

        cols = ("code", "name", "gender", "height_cm", "size_category", "age")
        self.tree = ttk.Treeview(table_frame, columns=cols, show="headings", height=7)
        headings = {
            "code": ("ID", 60),
            "name": ("Name", 170),
            "gender": ("Gender", 80),
            "height_cm": ("Height (cm)", 90),
            "size_category": ("Size", 80),
            "age": ("Age", 60),
        }
        for col, (text, width) in headings.items():
            self.tree.heading(col, text=text)
            self.tree.column(col, width=width, anchor=tk.CENTER if col != "name" else tk.W)

        scroll = ttk.Scrollbar(table_frame, orient=tk.VERTICAL, command=self.tree.yview)
        self.tree.configure(yscrollcommand=scroll.set)
        self.tree.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        scroll.pack(side=tk.RIGHT, fill=tk.Y)
        self.tree.bind("<<TreeviewSelect>>", self._on_select)
        self.tree.bind("<Double-1>", lambda _e: self.use_selected())

        # Add / Edit form
        form = ttk.LabelFrame(outer, text="Add / Update Person Profile", padding=10)
        form.pack(fill=tk.X, pady=(0, 8))

        self.person_num_var = tk.StringVar(
            value=str(next_person_number(self._output_root()))
        )
        self.name_var = tk.StringVar(value="")
        self.gender_var = tk.StringVar(value=PERSON_GENDERS[0])
        self.height_var = tk.StringVar(value="")
        self.size_var = tk.StringVar(value=PERSON_SIZE_CATEGORIES[1])
        self.age_var = tk.StringVar(value="")

        ttk.Label(form, text="Person #:").grid(row=0, column=0, sticky=tk.W, pady=3)
        ttk.Spinbox(
            form, from_=1, to=999, textvariable=self.person_num_var, width=6
        ).grid(row=0, column=1, sticky=tk.W, padx=(6, 14), pady=3)

        ttk.Label(form, text="Name:").grid(row=0, column=2, sticky=tk.W, pady=3)
        ttk.Entry(form, textvariable=self.name_var, width=26).grid(
            row=0, column=3, columnspan=3, sticky="ew", padx=(6, 0), pady=3
        )

        ttk.Label(form, text="Gender:").grid(row=1, column=0, sticky=tk.W, pady=3)
        ttk.Combobox(
            form,
            textvariable=self.gender_var,
            values=PERSON_GENDERS,
            state="readonly",
            width=10,
        ).grid(row=1, column=1, sticky=tk.W, padx=(6, 14), pady=3)

        ttk.Label(form, text="Height (cm):").grid(row=1, column=2, sticky=tk.W, pady=3)
        ttk.Entry(form, textvariable=self.height_var, width=10).grid(
            row=1, column=3, sticky=tk.W, padx=(6, 14), pady=3
        )

        ttk.Label(form, text="Size:").grid(row=1, column=4, sticky=tk.W, pady=3)
        ttk.Combobox(
            form,
            textvariable=self.size_var,
            values=PERSON_SIZE_CATEGORIES,
            state="readonly",
            width=10,
        ).grid(row=1, column=5, sticky=tk.W, padx=(6, 0), pady=3)

        ttk.Label(form, text="Age:").grid(row=2, column=0, sticky=tk.W, pady=3)
        ttk.Entry(form, textvariable=self.age_var, width=8).grid(
            row=2, column=1, sticky=tk.W, padx=(6, 14), pady=3
        )
        form.columnconfigure(3, weight=1)

        btns = ttk.Frame(outer)
        btns.pack(fill=tk.X)
        ttk.Button(btns, text="New", command=self.clear_form).pack(side=tk.LEFT)
        ttk.Button(btns, text="Save Profile", command=self.save_profile).pack(
            side=tk.LEFT, padx=(8, 0)
        )
        ttk.Button(btns, text="Use Selected", command=self.use_selected).pack(
            side=tk.LEFT, padx=(8, 0)
        )
        ttk.Button(btns, text="Close", command=self.close).pack(side=tk.RIGHT)

        self._profiles: list[PersonProfile] = []
        self.refresh()

    def _output_root(self) -> Path:
        return Path(self.app.output_dir_var.get().strip() or "sessions")

    def refresh(self) -> None:
        root = self._output_root()
        self.db_path_var.set(f"Database: {root / PERSONS_FILENAME}")
        for item in self.tree.get_children():
            self.tree.delete(item)
        self._profiles = load_person_profiles(root)
        for p in self._profiles:
            height_str = (
                str(int(p.height_cm))
                if float(p.height_cm).is_integer()
                else f"{p.height_cm:g}"
            )
            self.tree.insert(
                "",
                tk.END,
                iid=p.participant_code,
                values=(
                    p.participant_code,
                    p.name,
                    p.gender,
                    height_str,
                    p.size_category,
                    p.age,
                ),
            )

    def clear_form(self) -> None:
        self.person_num_var.set(str(next_person_number(self._output_root())))
        self.name_var.set("")
        self.gender_var.set(PERSON_GENDERS[0])
        self.height_var.set("")
        self.size_var.set(PERSON_SIZE_CATEGORIES[1])
        self.age_var.set("")

    def _on_select(self, _event: Any = None) -> None:
        sel = self.tree.selection()
        if not sel:
            return
        code = sel[0]
        for p in self._profiles:
            if p.participant_code == code:
                num = code.lstrip("P").lstrip("0") or "1"
                self.person_num_var.set(num)
                self.name_var.set(p.name)
                if p.gender in PERSON_GENDERS:
                    self.gender_var.set(p.gender)
                self.height_var.set(
                    str(int(p.height_cm))
                    if float(p.height_cm).is_integer()
                    else f"{p.height_cm:g}"
                )
                if p.size_category in PERSON_SIZE_CATEGORIES:
                    self.size_var.set(p.size_category)
                self.age_var.set(str(p.age))
                break

    def save_profile(self) -> PersonProfile | None:
        try:
            profile = PersonProfile.from_inputs(
                participant=self.person_num_var.get(),
                name=self.name_var.get(),
                gender=self.gender_var.get(),
                height_cm=self.height_var.get(),
                size_category=self.size_var.get(),
                age=self.age_var.get(),
            )
        except ValueError as exc:
            messagebox.showerror("Invalid Profile", str(exc), parent=self.win)
            return None

        csv_path = upsert_person_profile(self._output_root(), profile)
        self.refresh()
        if self.tree.exists(profile.participant_code):
            self.tree.selection_set(profile.participant_code)
        num = profile.participant_code.lstrip("P").lstrip("0") or "1"
        self.app.person_id_var.set(num)
        self.app._refresh_auto_take()
        self.app._append_log(
            f"Saved profile {profile.participant_code} ({profile.name}) to {csv_path}"
        )
        return profile

    def use_selected(self) -> None:
        sel = self.tree.selection()
        code = sel[0] if sel else f"P{int(self.person_num_var.get() or 1):02d}"
        num = code.lstrip("P").lstrip("0") or "1"
        self.app.person_id_var.set(num)
        self.app._refresh_auto_take()
        self.close()

    def focus(self) -> None:
        self.win.deiconify()
        self.win.lift()

    def close(self) -> None:
        self.app._profiles_window = None
        self.win.destroy()


class SawtCollectorApp:
    """Tkinter application controller for the Sawt XIAO-IMU BLE collector."""

    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title(f"Sawt PC BLE Collector")
        self.root.minsize(920, 620)

        self._ui_queue: queue.Queue[UiMessage] = queue.Queue()
        self._devices: list[DiscoveredDevice] = []
        self._semg_devices: list[DiscoveredDevice] = []
        self._profiles_window: PersonProfilesWindow | None = None
        self._bad_packets_window: BadPacketsWindow | None = None
        self._bad_packets: deque[BadPacketRecord] = deque(maxlen=1000)
        self._telemetry_lock = threading.Lock()
        self._pending_imu_sample: tuple[ImuSample, str] | None = None
        self._pending_semg_frame: tuple[SemgBt11Frame, str] | None = None
        self._pending_semg_sample: tuple[SemgSample, str] | None = None
        self._imu_rate_window: deque[tuple[int, int]] = deque()
        self._semg_rate_window: deque[tuple[int, int]] = deque()
        self._live_imu_count = 0
        self._live_semg_count = 0
        self._telemetry_dirty = False
        self._inline_semg_bars: list[ttk.Progressbar] = []
        self._prompts: list[PromptSentence] = []
        self._last_session_dir: Path | None = None
        self._worker_thread: threading.Thread | None = None
        self._worker_loop: asyncio.AbstractEventLoop | None = None
        self._stop_event: asyncio.Event | None = None
        self._is_busy = False
        self._is_recording = False
        self._packets_count = 0
        self._malformed_count = 0
        self._semg_packets_count = 0
        self._semg_malformed_count = 0
        self._inference: LiveInference | None = None
        self._live_session: LiveInference | None = None  # set while a recording feeds the model
        self._live_t0 = 0.0  # host monotonic seconds when that recording started
        self._live_demo_dir: Path | None = None
        self._class_bars: dict[str, tuple[ttk.Progressbar, tk.StringVar]] = {}

        # Tk variables
        self.simulate_var = tk.BooleanVar(value=False)
        self.device_var = tk.StringVar(value="")
        self.semg_device_var = tk.StringVar(value="")
        self.semg_service_uuid_var = tk.StringVar(value=DEFAULT_SEMG_SERVICE_UUID)
        self.semg_char_uuid_var = tk.StringVar(value=DEFAULT_SEMG_CHAR_UUID)
        self.output_dir_var = tk.StringVar(value=str(Path("sessions")))
        self.folder_structure_var = tk.StringVar(value="Sentence > Person > Takes")
        self.prompt_var = tk.StringVar(value="")
        self.person_id_var = tk.StringVar(value="1")
        self.auto_take_var = tk.BooleanVar(value=True)
        self.sentence_id_var = tk.StringVar(value="")
        self.sentence_text_var = tk.StringVar(value="")
        self.gloss_var = tk.StringVar(value="")
        self.take_var = tk.StringVar(value="")
        self.last_quality_var = tk.StringVar(value="—")

        self.status_var = tk.StringVar(value="Idle")
        self.packets_var = tk.StringVar(value="0")
        self.malformed_var = tk.StringVar(value="0")
        self.imu_rate_var = tk.StringVar(value="0.0 Hz")
        self.imu_mtu_var = tk.StringVar(value="—")
        self.last_utc_var = tk.StringVar(value="—")

        self.accel_x_var = tk.StringVar(value="—")
        self.accel_y_var = tk.StringVar(value="—")
        self.accel_z_var = tk.StringVar(value="—")
        self.gyro_x_var = tk.StringVar(value="—")
        self.gyro_y_var = tk.StringVar(value="—")
        self.gyro_z_var = tk.StringVar(value="—")

        self.semg_packets_var = tk.StringVar(value="0")
        self.semg_malformed_var = tk.StringVar(value="0")
        self.semg_rate_var = tk.StringVar(value="0.0 Hz")
        self.semg_mtu_var = tk.StringVar(value="—")
        self.semg_last_utc_var = tk.StringVar(value="—")
        self.semg_timestamp_var = tk.StringVar(value="—")
        self.semg_accel_var = tk.StringVar(value="—")
        self.semg_gyro_var = tk.StringVar(value="—")
        self.semg_angles_var = tk.StringVar(value="—")
        self.semg_battery_var = tk.StringVar(value="—")
        self.semg_channel_vars = [
            tk.StringVar(value="—") for _ in range(SEMG_CHANNEL_COUNT)
        ]

        self.model_var = tk.StringVar(value="No model loaded")
        self.live_enabled_var = tk.BooleanVar(value=True)
        self.live_demo_var = tk.BooleanVar(value=False)
        self.sign_var = tk.StringVar(value="—")
        self.sign_detail_var = tk.StringVar(value="Load a model trained with sawt-esl")

        self._build_ui()
        env_model = os.environ.get(ENV_MODEL_PATH, "").strip()
        if env_model:
            self.load_model(env_model)
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        self.root.after(50, self._poll_queue)

    def _build_ui(self) -> None:
        outer = ttk.Frame(self.root, padding=12)
        outer.pack(fill=tk.BOTH, expand=True)

        # 1. Device & Scan frame (Both IMU + SEMG PRO required)
        scan_frame = ttk.LabelFrame(
            outer, text="1. BLE Devices (IMU + 8-Ch SEMG PRO Required)", padding=10
        )
        scan_frame.pack(fill=tk.X, pady=(0, 8))

        row1 = ttk.Frame(scan_frame)
        row1.pack(fill=tk.X, pady=(0, 6))

        self.scan_btn = ttk.Button(row1, text="Scan Both", command=self.start_scan)
        self.scan_btn.pack(side=tk.LEFT)

        self.sim_check = ttk.Checkbutton(
            row1,
            text="Simulate (IMU + sEMG)",
            variable=self.simulate_var,
        )
        self.sim_check.pack(side=tk.LEFT, padx=(12, 0))

        row2 = ttk.Frame(scan_frame)
        row2.pack(fill=tk.X, pady=(0, 4))
        ttk.Label(row2, text="IMU Device:", width=14).pack(side=tk.LEFT)
        self.device_combo = ttk.Combobox(
            row2,
            textvariable=self.device_var,
            state="normal",
        )
        self.device_combo.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 0))

        row3 = ttk.Frame(scan_frame)
        row3.pack(fill=tk.X)
        ttk.Label(row3, text="SEMG PRO Device:", width=14).pack(side=tk.LEFT)
        self.semg_device_combo = ttk.Combobox(
            row3,
            textvariable=self.semg_device_var,
            state="normal",
        )
        self.semg_device_combo.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 0))

        # 2. Session & Recording frame
        rec_frame = ttk.LabelFrame(outer, text="2. Session Recording", padding=10)
        rec_frame.pack(fill=tk.X, pady=(0, 8))

        out_row = ttk.Frame(rec_frame)
        out_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(out_row, text="Output Dir:").pack(side=tk.LEFT)
        self.output_entry = ttk.Entry(out_row, textvariable=self.output_dir_var)
        self.output_entry.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 6))
        self.browse_btn = ttk.Button(
            out_row, text="Browse...", command=self._browse_output_dir
        )
        self.browse_btn.pack(side=tk.LEFT)

        struct_row = ttk.Frame(rec_frame)
        struct_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(struct_row, text="Folder Structure:").pack(side=tk.LEFT)
        self.folder_structure_combo = ttk.Combobox(
            struct_row,
            textvariable=self.folder_structure_var,
            values=tuple(FOLDER_STRUCTURE_LABELS.keys()),
            state="readonly",
            width=26,
        )
        self.folder_structure_combo.pack(side=tk.LEFT, padx=(8, 0))
        self.folder_structure_combo.bind(
            "<<ComboboxSelected>>", lambda _e: self._refresh_auto_take()
        )

        ctrl_row = ttk.Frame(rec_frame)
        ctrl_row.pack(fill=tk.X)

        self.start_btn = ttk.Button(
            ctrl_row, text="Start Recording", command=self.start_recording
        )
        self.start_btn.pack(side=tk.LEFT)

        self.stop_btn = ttk.Button(
            ctrl_row, text="Stop", command=self.stop_recording, state=tk.DISABLED
        )
        self.stop_btn.pack(side=tk.LEFT, padx=(8, 0))

        self.keep_btn = ttk.Button(
            ctrl_row,
            text="Keep (Valid)",
            command=lambda: self._mark_last_quality("valid"),
            state=tk.DISABLED,
        )
        self.keep_btn.pack(side=tk.RIGHT)
        self.discard_btn = ttk.Button(
            ctrl_row,
            text="Discard",
            command=lambda: self._mark_last_quality("discarded"),
            state=tk.DISABLED,
        )
        self.discard_btn.pack(side=tk.RIGHT, padx=(0, 6))
        self.quality_label = ttk.Label(
            ctrl_row, textvariable=self.last_quality_var, foreground="#555555"
        )
        self.quality_label.pack(side=tk.RIGHT, padx=(0, 8))

        # 2b. Sentence / Signing Label frame (optional, no PII)
        label_frame = ttk.LabelFrame(
            outer, text="2b. Dataset Prompts, Anonymous Signer & Sentence Label", padding=10
        )
        label_frame.pack(fill=tk.X, pady=(0, 8))

        prompt_row = ttk.Frame(label_frame)
        prompt_row.pack(fill=tk.X, pady=(0, 6))
        self.load_prompts_btn = ttk.Button(
            prompt_row, text="Load Prompts...", command=self._browse_prompts
        )
        self.load_prompts_btn.pack(side=tk.LEFT)
        self.prompt_combo = ttk.Combobox(
            prompt_row,
            textvariable=self.prompt_var,
            state="readonly",
        )
        self.prompt_combo.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 8))
        self.prompt_combo.bind("<<ComboboxSelected>>", self._on_prompt_selected)
        self.prev_prompt_btn = ttk.Button(
            prompt_row, text="Prev", width=6, command=lambda: self._step_prompt(-1)
        )
        self.prev_prompt_btn.pack(side=tk.LEFT)
        self.next_prompt_btn = ttk.Button(
            prompt_row, text="Next Sentence", command=lambda: self._step_prompt(1)
        )
        self.next_prompt_btn.pack(side=tk.LEFT, padx=(6, 0))

        lbl_row1 = ttk.Frame(label_frame)
        lbl_row1.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(lbl_row1, text="Person #:").pack(side=tk.LEFT)
        self.person_spin = ttk.Spinbox(
            lbl_row1,
            from_=1,
            to=999,
            textvariable=self.person_id_var,
            width=4,
            command=self._refresh_auto_take,
        )
        self.person_spin.pack(side=tk.LEFT, padx=(6, 4))
        self.person_spin.bind("<FocusOut>", lambda _e: self._refresh_auto_take())
        self.profiles_btn = ttk.Button(
            lbl_row1, text="Profiles...", command=self.open_profiles_window
        )
        self.profiles_btn.pack(side=tk.LEFT, padx=(0, 10))

        ttk.Label(lbl_row1, text="Sentence ID:").pack(side=tk.LEFT)
        self.sentence_id_entry = ttk.Entry(
            lbl_row1, textvariable=self.sentence_id_var, width=12
        )
        self.sentence_id_entry.pack(side=tk.LEFT, padx=(6, 10))

        ttk.Label(lbl_row1, text="Gloss:").pack(side=tk.LEFT)
        self.gloss_entry = ttk.Entry(
            lbl_row1, textvariable=self.gloss_var, width=16
        )
        self.gloss_entry.pack(side=tk.LEFT, padx=(6, 10))

        ttk.Label(lbl_row1, text="Take #:").pack(side=tk.LEFT)
        self.take_entry = ttk.Entry(
            lbl_row1, textvariable=self.take_var, width=5
        )
        self.take_entry.pack(side=tk.LEFT, padx=(6, 6))

        self.auto_take_check = ttk.Checkbutton(
            lbl_row1, text="Auto", variable=self.auto_take_var
        )
        self.auto_take_check.pack(side=tk.LEFT)

        lbl_row2 = ttk.Frame(label_frame)
        lbl_row2.pack(fill=tk.X)
        ttk.Label(lbl_row2, text="Sentence Text:").pack(side=tk.LEFT)
        self.sentence_text_entry = ttk.Entry(
            lbl_row2, textvariable=self.sentence_text_var
        )
        self.sentence_text_entry.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(6, 0))

        # 3. Side-by-side Live IMU & Live 8-Ch sEMG Telemetry
        live_row = ttk.Frame(outer)
        live_row.pack(fill=tk.X, pady=(0, 8))
        live_row.columnconfigure(0, weight=1)
        live_row.columnconfigure(1, weight=1)

        live_frame = ttk.LabelFrame(live_row, text="3. Live IMU Readout", padding=10)
        live_frame.grid(row=0, column=0, sticky="nsew", padx=(0, 6))

        stats_row = ttk.Frame(live_frame)
        stats_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(stats_row, text="Status:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.status_var, width=14).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(stats_row, text="Packets:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.packets_var, width=6).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(stats_row, text="Bad:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.malformed_var, width=4).pack(
            side=tk.LEFT, padx=(4, 4)
        )
        ttk.Button(
            stats_row,
            text="View",
            width=5,
            command=lambda: self.open_bad_packets_window("imu"),
        ).pack(side=tk.LEFT, padx=(0, 8))

        utc_row = ttk.Frame(live_frame)
        utc_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(utc_row, text="Rate:").pack(side=tk.LEFT)
        ttk.Label(utc_row, textvariable=self.imu_rate_var, width=9).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(utc_row, text="MTU:").pack(side=tk.LEFT)
        ttk.Label(utc_row, textvariable=self.imu_mtu_var, width=5).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(utc_row, text="Last UTC:").pack(side=tk.LEFT)
        ttk.Label(utc_row, textvariable=self.last_utc_var).pack(
            side=tk.LEFT, padx=(4, 0)
        )

        grid = ttk.Frame(live_frame)
        grid.pack(fill=tk.X)
        for col in range(4):
            grid.columnconfigure(col, weight=1)

        ttk.Label(grid, text="Accel X:").grid(row=0, column=0, sticky=tk.W)
        ttk.Label(grid, textvariable=self.accel_x_var).grid(row=0, column=1, sticky=tk.W)
        ttk.Label(grid, text="Gyro X:").grid(row=0, column=2, sticky=tk.W)
        ttk.Label(grid, textvariable=self.gyro_x_var).grid(row=0, column=3, sticky=tk.W)

        ttk.Label(grid, text="Accel Y:").grid(row=1, column=0, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.accel_y_var).grid(
            row=1, column=1, sticky=tk.W, pady=(4, 0)
        )
        ttk.Label(grid, text="Gyro Y:").grid(row=1, column=2, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.gyro_y_var).grid(
            row=1, column=3, sticky=tk.W, pady=(4, 0)
        )

        ttk.Label(grid, text="Accel Z:").grid(row=2, column=0, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.accel_z_var).grid(
            row=2, column=1, sticky=tk.W, pady=(4, 0)
        )
        ttk.Label(grid, text="Gyro Z:").grid(row=2, column=2, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.gyro_z_var).grid(
            row=2, column=3, sticky=tk.W, pady=(4, 0)
        )

        semg_live_frame = ttk.LabelFrame(
            live_row, text="3b. Live 8-Ch sEMG Readout (BT-11)", padding=10
        )
        semg_live_frame.grid(row=0, column=1, sticky="nsew", padx=(6, 0))

        semg_stats = ttk.Frame(semg_live_frame)
        semg_stats.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(semg_stats, text="Packets:").pack(side=tk.LEFT)
        ttk.Label(semg_stats, textvariable=self.semg_packets_var, width=6).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(semg_stats, text="Bad:").pack(side=tk.LEFT)
        ttk.Label(semg_stats, textvariable=self.semg_malformed_var, width=4).pack(
            side=tk.LEFT, padx=(4, 4)
        )
        ttk.Button(
            semg_stats,
            text="View",
            width=5,
            command=lambda: self.open_bad_packets_window("semg"),
        ).pack(side=tk.LEFT, padx=(0, 8))
        ttk.Label(semg_stats, text="Rate:").pack(side=tk.LEFT)
        ttk.Label(semg_stats, textvariable=self.semg_rate_var, width=9).pack(
            side=tk.LEFT, padx=(4, 8)
        )
        ttk.Label(semg_stats, text="MTU:").pack(side=tk.LEFT)
        ttk.Label(semg_stats, textvariable=self.semg_mtu_var, width=5).pack(
            side=tk.LEFT, padx=(4, 0)
        )

        semg_utc_row = ttk.Frame(semg_live_frame)
        semg_utc_row.pack(fill=tk.X, pady=(0, 4))
        ttk.Label(semg_utc_row, text="Last UTC:").pack(side=tk.LEFT)
        ttk.Label(semg_utc_row, textvariable=self.semg_last_utc_var).pack(
            side=tk.LEFT, padx=(4, 0)
        )

        semg_meta = ttk.Frame(semg_live_frame)
        semg_meta.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(semg_meta, text="Dev ms:").grid(row=0, column=0, sticky=tk.W)
        ttk.Label(semg_meta, textvariable=self.semg_timestamp_var, width=10).grid(
            row=0, column=1, sticky=tk.W, padx=(4, 8)
        )
        ttk.Label(semg_meta, text="Battery:").grid(row=0, column=2, sticky=tk.W)
        ttk.Label(semg_meta, textvariable=self.semg_battery_var, width=6).grid(
            row=0, column=3, sticky=tk.W, padx=(4, 8)
        )
        ttk.Label(semg_meta, text="Accel:").grid(row=1, column=0, sticky=tk.W, pady=(2, 0))
        ttk.Label(semg_meta, textvariable=self.semg_accel_var, width=14).grid(
            row=1, column=1, sticky=tk.W, padx=(4, 8), pady=(2, 0)
        )
        ttk.Label(semg_meta, text="Gyro:").grid(row=1, column=2, sticky=tk.W, pady=(2, 0))
        ttk.Label(semg_meta, textvariable=self.semg_gyro_var, width=14).grid(
            row=1, column=3, sticky=tk.W, padx=(4, 8), pady=(2, 0)
        )
        ttk.Label(semg_meta, text="Angles:").grid(row=1, column=4, sticky=tk.W, pady=(2, 0))
        ttk.Label(semg_meta, textvariable=self.semg_angles_var, width=14).grid(
            row=1, column=5, sticky=tk.W, padx=(4, 0), pady=(2, 0)
        )

        semg_grid = ttk.Frame(semg_live_frame)
        semg_grid.pack(fill=tk.X)
        semg_grid.columnconfigure(1, weight=1)
        semg_grid.columnconfigure(4, weight=1)

        self._inline_semg_bars = []
        for idx in range(SEMG_CHANNEL_COUNT):
            row_i = idx // 2
            col_base = (idx % 2) * 3
            ttk.Label(semg_grid, text=f"CH{idx + 1}:", width=4).grid(
                row=row_i, column=col_base, sticky=tk.W, pady=2
            )
            bar = ttk.Progressbar(semg_grid, maximum=2000, mode="determinate")
            bar.grid(
                row=row_i,
                column=col_base + 1,
                sticky="ew",
                padx=(4, 6),
                pady=2,
            )
            ttk.Label(
                semg_grid, textvariable=self.semg_channel_vars[idx], width=7
            ).grid(
                row=row_i,
                column=col_base + 2,
                sticky=tk.E,
                padx=(0, 10 if idx % 2 == 0 else 0),
                pady=2,
            )
            self._inline_semg_bars.append(bar)

        # 4. Live sign recognition (optional; needs tools/esl-model installed)
        sign_frame = ttk.LabelFrame(
            outer, text="4. Live Sign Recognition (ESL model)", padding=10
        )
        sign_frame.pack(fill=tk.X, pady=(0, 8))

        sign_row1 = ttk.Frame(sign_frame)
        sign_row1.pack(fill=tk.X, pady=(0, 6))
        self.load_model_btn = ttk.Button(
            sign_row1, text="Load Model...", command=self._browse_model
        )
        self.load_model_btn.pack(side=tk.LEFT)
        ttk.Label(sign_row1, textvariable=self.model_var).pack(side=tk.LEFT, padx=(8, 12))
        self.live_demo_check = ttk.Checkbutton(
            sign_row1,
            text="Live demo (don't save takes)",
            variable=self.live_demo_var,
        )
        self.live_demo_check.pack(side=tk.RIGHT)
        self.live_check = ttk.Checkbutton(
            sign_row1, text="Recognise while recording", variable=self.live_enabled_var
        )
        self.live_check.pack(side=tk.RIGHT, padx=(0, 12))

        sign_row2 = ttk.Frame(sign_frame)
        sign_row2.pack(fill=tk.X)
        sign_left = ttk.Frame(sign_row2)
        sign_left.pack(side=tk.LEFT, padx=(0, 16))
        self.sign_label = tk.Label(
            sign_left, textvariable=self.sign_var, font=("Segoe UI", 22, "bold"),
            width=12, anchor=tk.W,
        )
        self.sign_label.pack(anchor=tk.W)
        self._sign_fg = self.sign_label.cget("fg")
        ttk.Label(sign_left, textvariable=self.sign_detail_var).pack(anchor=tk.W)
        self._class_bars_frame = ttk.Frame(sign_row2)
        self._class_bars_frame.pack(side=tk.LEFT, fill=tk.X, expand=True)

        # 5. Activity Log
        log_frame = ttk.LabelFrame(outer, text="5. Activity Log", padding=8)
        log_frame.pack(fill=tk.BOTH, expand=True)

        self.log_text = scrolledtext.ScrolledText(
            log_frame, height=4, state=tk.DISABLED, wrap=tk.WORD
        )
        self.log_text.pack(fill=tk.BOTH, expand=True)

    def _append_log(self, message: str) -> None:
        self.log_text.configure(state=tk.NORMAL)
        self.log_text.insert(tk.END, message + "\n")
        self.log_text.see(tk.END)
        self.log_text.configure(state=tk.DISABLED)

    def _browse_output_dir(self) -> None:
        chosen = filedialog.askdirectory(
            title="Select Session Output Directory",
            initialdir=self.output_dir_var.get() or ".",
        )
        if chosen:
            self.output_dir_var.set(chosen)

    def _set_controls_state(self, *, busy: bool, recording: bool) -> None:
        self._is_busy = busy
        self._is_recording = recording
        idle_state = tk.DISABLED if busy else tk.NORMAL
        self.scan_btn.configure(state=idle_state)
        self.sim_check.configure(state=idle_state)
        self.device_combo.configure(state=idle_state)
        self.semg_device_combo.configure(state=idle_state)
        self.output_entry.configure(state=idle_state)
        self.browse_btn.configure(state=idle_state)
        self.folder_structure_combo.configure(state="disabled" if busy else "readonly")
        self.load_prompts_btn.configure(state=idle_state)
        self.prompt_combo.configure(state="disabled" if busy else "readonly")
        self.prev_prompt_btn.configure(state=idle_state)
        self.next_prompt_btn.configure(state=idle_state)
        self.person_spin.configure(state=idle_state)
        self.profiles_btn.configure(state=idle_state)
        self.sentence_id_entry.configure(state=idle_state)
        self.sentence_text_entry.configure(state=idle_state)
        self.gloss_entry.configure(state=idle_state)
        self.take_entry.configure(state=idle_state)
        self.auto_take_check.configure(state=idle_state)
        self.start_btn.configure(state=idle_state)
        self.stop_btn.configure(state=tk.NORMAL if recording else tk.DISABLED)
        has_last = (not busy) and (self._last_session_dir is not None)
        self.keep_btn.configure(state=tk.NORMAL if has_last else tk.DISABLED)
        self.discard_btn.configure(state=tk.NORMAL if has_last else tk.DISABLED)
        self.load_model_btn.configure(state=idle_state)
        self.live_check.configure(state=idle_state)
        self.live_demo_check.configure(state=idle_state)

    # ---- 4. live sign recognition ----------------------------------------------------------------
    def _browse_model(self) -> None:
        chosen = filedialog.askopenfilename(
            title="Select ESL Model Bundle (from sawt-esl train)",
            filetypes=[("Model bundle", "*.joblib"), ("All files", "*.*")],
        )
        if chosen:
            self.load_model(chosen)

    def load_model(self, path: str | Path) -> bool:
        """Load a model bundle for live recognition; reports problems in the log, never raises."""
        reason = esl_import_error()
        if reason:
            self.model_var.set("ESL model package not installed")
            self._append_log(f"ERROR: {reason}")
            return False
        try:
            inference = LiveInference(path, self._on_live_event)
        except Exception as exc:  # noqa: BLE001 - any unreadable file is a user error here
            self._append_log(f"ERROR: Could not load model {path}: {exc}")
            return False
        if self._inference is not None:
            self._inference.stop()
        self._inference = inference
        self.model_var.set(
            f"{inference.model_path.name}: {inference.cfg.model}, "
            f"{len(inference.classes)} signs, trained on {inference.trained_on} takes"
        )
        for child in self._class_bars_frame.winfo_children():
            child.destroy()
        self._class_bars = {}
        rows = 4  # more signs wrap into extra columns, so the window does not grow taller
        for i, name in enumerate(inference.classes):
            row, col = i % rows, 3 * (i // rows)
            self._class_bars_frame.columnconfigure(col + 1, weight=1)
            ttk.Label(self._class_bars_frame, text=name, width=12).grid(
                row=row, column=col, sticky=tk.W
            )
            bar = ttk.Progressbar(self._class_bars_frame, maximum=100, mode="determinate")
            bar.grid(row=row, column=col + 1, sticky="ew", padx=(4, 6), pady=1)
            pct = tk.StringVar(value="")
            ttk.Label(self._class_bars_frame, textvariable=pct, width=5).grid(
                row=row, column=col + 2, sticky=tk.E, padx=(0, 10)
            )
            self._class_bars[name] = (bar, pct)
        self.sign_var.set("—")
        self.sign_detail_var.set(
            "Ready: signs are recognised while recording "
            f"(result ~{inference.live_config.end_quiet_s:.1f} s after each sign ends)"
        )
        self._append_log(
            f"Loaded ESL model {inference.model_path} (signs: {', '.join(inference.classes)})."
        )
        return True

    def _on_live_event(self, event: Any) -> None:
        """Called on the inference worker thread: hand the event to the Tk thread."""
        if isinstance(event, Exception):
            self._ui_queue.put(UiMessage("live_error", f"{type(event).__name__}: {event}"))
        elif hasattr(event, "label"):
            self._ui_queue.put(UiMessage("live_prediction", event))
        else:
            self._ui_queue.put(UiMessage("live_started", event))

    def _show_probabilities(self, probabilities: dict[str, float]) -> None:
        for name, (bar, pct) in self._class_bars.items():
            p = probabilities.get(name, 0.0)
            bar["value"] = 100 * p
            pct.set(f"{100 * p:.0f}%")

    def _finish_live_take(
        self, inference: LiveInference, session_dir: Path | None, demo_root: Path | None
    ) -> None:
        """Worker thread after a recording: stop the live stream, classify the whole take, and
        delete the temporary output folder if it was a live-demo recording."""
        try:
            inference.stop()
            result: Any = None
            if session_dir is not None:
                try:
                    result = inference.classify_take(session_dir)
                except Exception as exc:  # noqa: BLE001 - e.g. a take too short to classify
                    result = f"{type(exc).__name__}: {exc}"
            self._ui_queue.put(UiMessage("live_take_done", (result, demo_root is not None)))
        finally:
            if demo_root is not None:
                shutil.rmtree(demo_root, ignore_errors=True)

    def _selected_folder_structure(self) -> FolderStructure:
        return FOLDER_STRUCTURE_LABELS.get(
            self.folder_structure_var.get(), "sentence_person_takes"
        )

    def _refresh_auto_take(self) -> None:
        if not self.auto_take_var.get():
            return
        output_dir = Path(self.output_dir_var.get().strip() or "sessions")
        try:
            next_t = next_take_number(
                output_dir,
                sentence_id=self.sentence_id_var.get().strip() or None,
                gloss=self.gloss_var.get().strip() or None,
                participant_code=self.person_id_var.get().strip() or None,
                folder_structure=self._selected_folder_structure(),
            )
            self.take_var.set(str(next_t))
        except ValueError:
            pass

    def apply_prompt(self, prompt: PromptSentence) -> None:
        """Populate sentence fields from a PromptSentence and refresh Take #."""
        self.sentence_id_var.set(prompt.sentence_id)
        self.gloss_var.set(prompt.gloss or "")
        self.sentence_text_var.set(prompt.sentence_text)
        self._refresh_auto_take()

    def _browse_prompts(self) -> None:
        chosen = filedialog.askopenfilename(
            title="Select Sentence Prompt List (.json or .csv)",
            filetypes=[("Prompt files", "*.json *.csv"), ("All files", "*.*")],
        )
        if not chosen:
            return
        try:
            prompts = load_prompt_list(Path(chosen))
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("Load Prompts Failed", str(exc))
            return
        if not prompts:
            messagebox.showwarning("Empty Prompts", "No sentences found in the selected file.")
            return
        self._prompts = prompts
        labels = [p.display_label() for p in prompts]
        self.prompt_combo["values"] = labels
        self.prompt_var.set(labels[0])
        self.apply_prompt(prompts[0])
        self._append_log(f"Loaded {len(prompts)} prompt sentence(s) from {Path(chosen).name}.")

    def _on_prompt_selected(self, _event=None) -> None:
        idx = self.prompt_combo.current()
        if 0 <= idx < len(self._prompts):
            self.apply_prompt(self._prompts[idx])

    def _step_prompt(self, delta: int) -> None:
        if not self._prompts:
            return
        cur = self.prompt_combo.current()
        if cur < 0:
            nxt = 0
        else:
            nxt = (cur + delta) % len(self._prompts)
        self.prompt_combo.current(nxt)
        self.apply_prompt(self._prompts[nxt])

    def _set_quality_badge(self, status: QualityStatus | None) -> None:
        if status == "pending":
            self.last_quality_var.set("REVIEW: PENDING")
            self.quality_label.configure(foreground="#b45309")
        elif status == "valid":
            self.last_quality_var.set("SAVED: VALID")
            self.quality_label.configure(foreground="#15803d")
        elif status == "discarded":
            self.last_quality_var.set("DISCARDED")
            self.quality_label.configure(foreground="#b91c1c")
        else:
            self.last_quality_var.set("—")
            self.quality_label.configure(foreground="#555555")

    def _mark_last_quality(self, status: QualityStatus) -> None:
        if self._last_session_dir is None:
            return
        output_dir = Path(self.output_dir_var.get().strip() or "sessions")
        try:
            update_session_quality(
                self._last_session_dir, status, output_root=output_dir
            )
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("Update Quality Failed", str(exc))
            return
        self._set_quality_badge(status)
        if status == "valid":
            self._refresh_auto_take()
        self._append_log(
            f"Updated {self._last_session_dir.name} -> quality_status={status} (metadata.json & index.csv)."
        )

    def current_signing_label(self, *, resolve_auto_take: bool = False) -> SigningLabel | None:
        """Build a normalized SigningLabel from the GUI sentence fields."""
        raw_take = self.take_var.get().strip()
        take_val: int | None = None
        if raw_take:
            take_val = int(raw_take)
        elif resolve_auto_take and self.auto_take_var.get():
            output_dir = Path(self.output_dir_var.get().strip() or "sessions")
            take_val = next_take_number(
                output_dir,
                sentence_id=self.sentence_id_var.get().strip() or None,
                gloss=self.gloss_var.get().strip() or None,
                participant_code=self.person_id_var.get().strip() or None,
                folder_structure=self._selected_folder_structure(),
            )
            self.take_var.set(str(take_val))

        return SigningLabel.from_inputs(
            sentence_text=self.sentence_text_var.get(),
            sentence_id=self.sentence_id_var.get(),
            gloss=self.gloss_var.get(),
            participant_code=self.person_id_var.get(),
            take=take_val,
        )

    def open_profiles_window(self) -> PersonProfilesWindow:
        """Open or focus the Person Profiles window backed by persons.csv."""
        if self._profiles_window is None:
            self._profiles_window = PersonProfilesWindow(self)
        else:
            self._profiles_window.refresh()
            self._profiles_window.focus()
        return self._profiles_window

    def _selected_device_query(self) -> str | None:
        raw = self.device_var.get().strip()
        if not raw:
            return None
        for dev in self._devices:
            if format_device_label(dev) == raw:
                return dev.address
        return raw

    def _selected_semg_device_query(self) -> str | None:
        raw = self.semg_device_var.get().strip()
        if not raw:
            return None
        semg_uuid = self.semg_service_uuid_var.get().strip() or DEFAULT_SEMG_SERVICE_UUID
        for dev in self._semg_devices:
            if format_device_label(dev, service_uuid=semg_uuid, semg_mode=True) == raw:
                return dev.address
        return raw

    def start_scan(self) -> None:
        if self._is_busy:
            return
        self._set_controls_state(busy=True, recording=False)
        self.status_var.set("Scanning...")
        simulate = self.simulate_var.get()
        semg_uuid = self.semg_service_uuid_var.get().strip() or DEFAULT_SEMG_SERVICE_UUID
        self._append_log(
            "Scanning (simulated IMU + sEMG)..."
            if simulate
            else "Scanning for IMU & SEMG PRO BLE devices..."
        )

        def _worker() -> None:
            loop = asyncio.new_event_loop()
            asyncio.set_event_loop(loop)
            try:
                if simulate:
                    devices = [
                        DiscoveredDevice(
                            name=SIMULATED_DEVICE_NAME,
                            address=SIMULATED_DEVICE_ADDRESS,
                            rssi=None,
                            service_uuids=(DEFAULT_SERVICE_UUID,),
                        ),
                        DiscoveredDevice(
                            name=SIMULATED_SEMG_DEVICE_NAME,
                            address=SIMULATED_SEMG_DEVICE_ADDRESS,
                            rssi=None,
                            service_uuids=(semg_uuid,),
                        ),
                    ]
                else:
                    devices = loop.run_until_complete(
                        scan_devices(
                            timeout=5.0,
                            include_all=True,
                            hide_unnamed=True,
                        )
                    )
                self._ui_queue.put(UiMessage("scan_done", devices))
            except Exception as exc:  # noqa: BLE001
                self._ui_queue.put(UiMessage("error", f"Scan failed: {exc}"))
            finally:
                loop.close()

        self._worker_thread = threading.Thread(target=_worker, daemon=True)
        self._worker_thread.start()

    def start_recording(self) -> None:
        if self._is_busy:
            return

        output_dir = Path(self.output_dir_var.get().strip() or "sessions")
        device_query = self._selected_device_query()
        semg_device_query = self._selected_semg_device_query()
        simulate = self.simulate_var.get()
        semg_service_uuid = (
            self.semg_service_uuid_var.get().strip() or DEFAULT_SEMG_SERVICE_UUID
        )
        semg_char_uuid = (
            self.semg_char_uuid_var.get().strip() or DEFAULT_SEMG_CHAR_UUID
        )
        try:
            signing_label = self.current_signing_label(resolve_auto_take=True)
        except ValueError:
            messagebox.showerror(
                "Invalid Take", "Take # must be a positive integer."
            )
            return

        # Read Tk state here: the recording worker thread must not touch Tk variables.
        folder_structure = self._selected_folder_structure()

        # Live recognition: the BLE callbacks below also feed every packet to the model.
        live = self._inference if self.live_enabled_var.get() else None
        demo_root: Path | None = None
        if live is not None and self.live_demo_var.get():
            demo_root = Path(tempfile.mkdtemp(prefix="sawt-live-demo-"))
            output_dir = demo_root  # deleted again when the recording ends
        self._live_session = live
        self._live_demo_dir = demo_root
        if live is not None:
            live.start()
            self._live_t0 = time.monotonic()
            self.sign_var.set("…")
            self.sign_label.configure(fg=self._sign_fg)
            self.sign_detail_var.set("Listening: sign, then rest ~2 s for the result")
            self._show_probabilities({})

        self._packets_count = 0
        self._malformed_count = 0
        self._semg_packets_count = 0
        self._semg_malformed_count = 0
        with self._telemetry_lock:
            self._pending_imu_sample = None
            self._pending_semg_frame = None
            self._pending_semg_sample = None
            self._imu_rate_window.clear()
            self._semg_rate_window.clear()
            self._live_imu_count = 0
            self._live_semg_count = 0
            self._telemetry_dirty = False
        self.packets_var.set("0")
        self.malformed_var.set("0")
        self.imu_rate_var.set("0.0 Hz")
        self.imu_mtu_var.set("—")
        self.last_utc_var.set("—")
        self.semg_packets_var.set("0")
        self.semg_malformed_var.set("0")
        self.semg_rate_var.set("0.0 Hz")
        self.semg_mtu_var.set("—")
        self.semg_last_utc_var.set("—")
        self.semg_timestamp_var.set("—")
        self.semg_accel_var.set("—")
        self.semg_gyro_var.set("—")
        self.semg_angles_var.set("—")
        self.semg_battery_var.set("—")
        self._set_controls_state(busy=True, recording=True)
        self.status_var.set("Connecting...")
        self._append_log(
            f"Starting dual IMU + sEMG {'simulated ' if simulate else ''}recording to {output_dir}..."
        )

        def _on_sample(sample: ImuSample, utc_ts: str, mono_ns: int) -> None:
            if live is not None:
                live.feed_imu(sample, mono_ns)
            with self._telemetry_lock:
                self._live_imu_count += 1
                self._imu_rate_window.append((mono_ns, 1))
                self._pending_imu_sample = (sample, utc_ts)
                self._telemetry_dirty = True

        def _on_semg_frame(frame: SemgBt11Frame, utc_ts: str, mono_ns: int) -> None:
            if live is not None:
                live.feed_semg_frame(frame, mono_ns)
            count = len(frame.samples)
            with self._telemetry_lock:
                self._live_semg_count += count
                self._semg_rate_window.append((mono_ns, count))
                self._pending_semg_frame = (frame, utc_ts)
                self._telemetry_dirty = True

        def _on_bad_packet(record: BadPacketRecord) -> None:
            self._ui_queue.put(UiMessage("bad_packet", record))

        def _on_mtu(device: str, mtu: int | None) -> None:
            self._ui_queue.put(UiMessage("mtu", (device, mtu)))

        def _worker() -> None:
            loop = asyncio.new_event_loop()
            asyncio.set_event_loop(loop)
            stop_event = asyncio.Event()
            self._worker_loop = loop
            self._stop_event = stop_event

            async def _run() -> CollectionSummary:
                if simulate:
                    async with SimulatedXiaoImuGattServer(
                        name=device_query or SIMULATED_DEVICE_NAME,
                        service_uuid=DEFAULT_SERVICE_UUID,
                        char_uuid=DEFAULT_IMU_CHAR_UUID,
                    ) as imu_server, SimulatedSemgProGattServer(
                        name=semg_device_query or SIMULATED_SEMG_DEVICE_NAME,
                        service_uuid=semg_service_uuid,
                        char_uuid=semg_char_uuid,
                    ) as semg_server:
                        return await collect_dual_from_clients(
                            imu_server,
                            semg_server,
                            output_dir=output_dir,
                            imu_service_uuid=DEFAULT_SERVICE_UUID,
                            imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                            semg_service_uuid=semg_service_uuid,
                            semg_char_uuid=semg_char_uuid,
                            imu_device_name=imu_server.name,
                            imu_device_address=imu_server.address,
                            semg_device_name=semg_server.name,
                            semg_device_address=semg_server.address,
                            stop_event=stop_event,
                            simulated=True,
                            signing_label=signing_label,
                            quality_status="pending",
                            folder_structure=folder_structure,
                            on_sample=_on_sample,
                            on_semg_frame=_on_semg_frame,
                            on_bad_packet=_on_bad_packet,
                            on_mtu=_on_mtu,
                        )
                return await collect_dual_session(
                    imu_device_query=device_query,
                    semg_device_query=semg_device_query,
                    output_dir=output_dir,
                    imu_service_uuid=DEFAULT_SERVICE_UUID,
                    imu_char_uuid=DEFAULT_IMU_CHAR_UUID,
                    semg_service_uuid=semg_service_uuid,
                    semg_char_uuid=semg_char_uuid,
                    stop_event=stop_event,
                    signing_label=signing_label,
                    quality_status="pending",
                    folder_structure=folder_structure,
                    on_sample=_on_sample,
                    on_semg_frame=_on_semg_frame,
                    on_bad_packet=_on_bad_packet,
                    on_mtu=_on_mtu,
                )

            try:
                summary = loop.run_until_complete(_run())
                self._ui_queue.put(UiMessage("record_done", summary))
            except Exception as exc:  # noqa: BLE001
                self._ui_queue.put(UiMessage("error", f"Recording failed: {exc}"))
            finally:
                self._worker_loop = None
                self._stop_event = None
                loop.close()

        self._worker_thread = threading.Thread(target=_worker, daemon=True)
        self._worker_thread.start()

    def stop_recording(self) -> None:
        loop = self._worker_loop
        stop_event = self._stop_event
        if loop is not None and stop_event is not None and not loop.is_closed():
            self.status_var.set("Stopping...")
            self.stop_btn.configure(state=tk.DISABLED)
            loop.call_soon_threadsafe(stop_event.set)

    def handle_ui_message(self, msg: UiMessage) -> None:
        """Apply a single UiMessage to widget state (separated for unit testing)."""
        if msg.kind == "scan_done":
            devices: list[DiscoveredDevice] = msg.payload
            semg_uuid = (
                self.semg_service_uuid_var.get().strip() or DEFAULT_SEMG_SERVICE_UUID
            )
            self._devices = list(devices)
            self._semg_devices = sorted(
                devices,
                key=lambda d: (
                    not is_semg_device(
                        d.name, d.service_uuids, service_uuid=semg_uuid
                    ),
                    d.name is None or not d.name.strip(),
                    -(d.rssi if d.rssi is not None else -999),
                    (d.name or "").lower(),
                    d.address,
                ),
            )
            imu_labels = [format_device_label(d) for d in self._devices]
            semg_labels = [
                format_device_label(d, service_uuid=semg_uuid, semg_mode=True)
                for d in self._semg_devices
            ]
            self.device_combo["values"] = imu_labels
            self.semg_device_combo["values"] = semg_labels
            if imu_labels:
                self.device_var.set(imu_labels[0])
                self.semg_device_var.set(semg_labels[0])
                self._append_log(f"Found {len(imu_labels)} device(s).")
            else:
                self.device_var.set("")
                self.semg_device_var.set("")
                self._append_log("No matching BLE devices found.")
            self.status_var.set("Idle")
            self._set_controls_state(busy=False, recording=False)

        elif msg.kind == "sample":
            sample, utc_ts = msg.payload
            self._packets_count += 1
            if self._is_recording:
                self.status_var.set("Recording")
            self.packets_var.set(str(self._packets_count))
            self.last_utc_var.set(utc_ts)
            self.accel_x_var.set(f"{sample.accel_x_g:+.3f} g ({sample.accel_x_mg} mg)")
            self.accel_y_var.set(f"{sample.accel_y_g:+.3f} g ({sample.accel_y_mg} mg)")
            self.accel_z_var.set(f"{sample.accel_z_g:+.3f} g ({sample.accel_z_mg} mg)")
            self.gyro_x_var.set(f"{sample.gyro_x_dps:+.1f} dps")
            self.gyro_y_var.set(f"{sample.gyro_y_dps:+.1f} dps")
            self.gyro_z_var.set(f"{sample.gyro_z_dps:+.1f} dps")

        elif msg.kind == "malformed":
            self._malformed_count += 1
            self.malformed_var.set(str(self._malformed_count))
            self._append_log(f"WARNING: Dropped malformed IMU packet: {msg.payload}")

        elif msg.kind == "semg_frame":
            frame, utc_ts = msg.payload
            self._semg_packets_count += len(frame.samples)
            if self._is_recording:
                self.status_var.set("Recording (Dual)")
            self.semg_packets_var.set(str(self._semg_packets_count))
            self.semg_last_utc_var.set(utc_ts)
            self.semg_timestamp_var.set(f"{frame.timestamp_ms}")
            self.semg_accel_var.set(", ".join(str(v) for v in frame.accel_xyz))
            self.semg_gyro_var.set(", ".join(str(v) for v in frame.gyro_xyz))
            self.semg_angles_var.set(", ".join(str(v) for v in frame.angles_pry))
            self.semg_battery_var.set(f"{frame.battery_level}%")
            if frame.samples:
                last_sample = frame.samples[-1]
                for idx, val in enumerate(last_sample.channels[:SEMG_CHANNEL_COUNT]):
                    self.semg_channel_vars[idx].set(f"{val:d}")
                    if idx < len(self._inline_semg_bars):
                        self._inline_semg_bars[idx]["value"] = _semg_bar_value(val)

        elif msg.kind == "semg_sample":
            semg_sample, utc_ts = msg.payload
            self._semg_packets_count += 1
            if self._is_recording:
                self.status_var.set("Recording (Dual)")
            self.semg_packets_var.set(str(self._semg_packets_count))
            self.semg_last_utc_var.set(utc_ts)
            for idx, val in enumerate(semg_sample.channels[:SEMG_CHANNEL_COUNT]):
                self.semg_channel_vars[idx].set(f"{val:+d}")
                if idx < len(self._inline_semg_bars):
                    self._inline_semg_bars[idx]["value"] = _semg_bar_value(val)

        elif msg.kind == "semg_malformed":
            self._semg_malformed_count += 1
            self.semg_malformed_var.set(str(self._semg_malformed_count))
            self._append_log(f"WARNING: Dropped malformed sEMG packet: {msg.payload}")

        elif msg.kind == "bad_packet":
            record: BadPacketRecord = msg.payload
            self._bad_packets.append(record)
            if record.device == "imu":
                self._malformed_count += 1
                self.malformed_var.set(str(self._malformed_count))
                count = self._malformed_count
            else:
                self._semg_malformed_count += 1
                self.semg_malformed_var.set(str(self._semg_malformed_count))
                count = self._semg_malformed_count
            if count <= 20 or count % 50 == 0:
                hex_preview = (
                    record.raw_hex
                    if len(record.raw_hex) <= 48
                    else record.raw_hex[:48] + " ..."
                )
                self._append_log(
                    f"WARNING: Bad {record.device.upper()} packet #{count} "
                    f"({record.length} B): {record.reason} | hex={hex_preview}"
                )
            if self._bad_packets_window is not None:
                self._bad_packets_window.append_record(record)

        elif msg.kind == "mtu":
            device, mtu = msg.payload
            label = str(mtu) if mtu is not None else "n/a"
            if device == "imu":
                self.imu_mtu_var.set(label)
            else:
                self.semg_mtu_var.set(label)

        elif msg.kind == "record_done":
            summary: CollectionSummary = msg.payload
            live, demo_root = self._end_live_session()
            if demo_root is None:
                self._last_session_dir = summary.session_dir
                self._set_quality_badge("pending")
            self.status_var.set("Idle")
            self._set_controls_state(busy=False, recording=False)
            self._refresh_auto_take()
            if demo_root is None:
                self._append_log(
                    f"Saved {summary.packets_received} IMU + {summary.semg_packets_received} sEMG packet(s) to {summary.session_dir} [PENDING REVIEW]"
                )
            else:
                self._append_log(
                    f"Live demo: {summary.packets_received} IMU + {summary.semg_packets_received} sEMG packet(s) received, take not saved."
                )
            if live is not None:
                threading.Thread(
                    target=self._finish_live_take,
                    args=(live, summary.session_dir, demo_root),
                    daemon=True,
                ).start()

        elif msg.kind == "error":
            live, demo_root = self._end_live_session()
            if live is not None:
                threading.Thread(
                    target=self._finish_live_take, args=(live, None, demo_root), daemon=True
                ).start()
            self.status_var.set("Error")
            self._set_controls_state(busy=False, recording=False)
            self._append_log(f"ERROR: {msg.payload}")

        elif msg.kind == "live_started":
            started = msg.payload
            self.sign_var.set("…")
            self.sign_label.configure(fg=self._sign_fg)
            self.sign_detail_var.set(
                f"Sign in progress (started at {started.t_start - self._live_t0:.1f} s)"
            )

        elif msg.kind == "live_prediction":
            pred = msg.payload
            self.sign_var.set(pred.label + ("?" if pred.uncertain else ""))
            self.sign_label.configure(fg="gray50" if pred.uncertain else self._sign_fg)
            self.sign_detail_var.set(
                f"{pred.confidence:.0%} confident"
                + (" (uncertain)" if pred.uncertain else "")
                + f" · {pred.duration_s:.1f} s sign at {pred.t_start - self._live_t0:.1f} s"
            )
            self._show_probabilities(pred.probabilities)
            self._append_log(
                f"Sign: {pred.label} {pred.confidence:.0%}"
                + (" (uncertain)" if pred.uncertain else "")
                + f" [{pred.t_start - self._live_t0:.1f}-{pred.t_end - self._live_t0:.1f} s,"
                f" shown {pred.latency_s:.1f} s after it ended]"
            )

        elif msg.kind == "live_error":
            self.sign_detail_var.set("Live recognition failed (see log)")
            self._append_log(f"ERROR: Live recognition: {msg.payload}")

        elif msg.kind == "live_take_done":
            result, demo = msg.payload
            what = "Demo take" if demo else "Whole take"
            if isinstance(result, str):
                self._append_log(f"{what} could not be classified: {result}")
            elif result is not None:
                note = "" if result.segment_found else " (no clear gesture found)"
                self._append_log(
                    f"{what} classified as {result.label} {result.confidence:.0%}{note}."
                )

    def _end_live_session(self) -> tuple[LiveInference | None, Path | None]:
        live, demo_root = self._live_session, self._live_demo_dir
        self._live_session = None
        self._live_demo_dir = None
        return live, demo_root

    def open_bad_packets_window(self, device_filter: str = "all") -> None:
        """Open (or focus) the live Bad Packets inspector window."""
        if (
            self._bad_packets_window is not None
            and self._bad_packets_window.win.winfo_exists()
        ):
            self._bad_packets_window.set_filter(device_filter)
            self._bad_packets_window.win.lift()
            return
        self._bad_packets_window = BadPacketsWindow(self, initial_filter=device_filter)

    def _flush_live_snapshots(self) -> None:
        """Render coalesced IMU/sEMG snapshots and rolling 1 s Hz at ~20 Hz."""
        now_ns = time.monotonic_ns()
        with self._telemetry_lock:
            dirty = self._telemetry_dirty
            imu_item = self._pending_imu_sample
            semg_frame_item = self._pending_semg_frame
            semg_sample_item = self._pending_semg_sample
            imu_count = self._live_imu_count
            semg_count = self._live_semg_count
            imu_hz = _compute_window_hz(self._imu_rate_window, now_ns)
            semg_hz = _compute_window_hz(self._semg_rate_window, now_ns)
            self._pending_imu_sample = None
            self._pending_semg_frame = None
            self._pending_semg_sample = None
            self._telemetry_dirty = False

        if self._is_recording or dirty:
            self.imu_rate_var.set(f"{imu_hz:.1f} Hz")
            self.semg_rate_var.set(f"{semg_hz:.1f} Hz")

        if not dirty:
            return

        if imu_item is not None:
            sample, utc_ts = imu_item
            self._packets_count = imu_count
            if self._is_recording:
                self.status_var.set("Recording (Dual)")
            self.packets_var.set(str(imu_count))
            self.last_utc_var.set(utc_ts)
            self.accel_x_var.set(f"{sample.accel_x_g:+.3f} g ({sample.accel_x_mg} mg)")
            self.accel_y_var.set(f"{sample.accel_y_g:+.3f} g ({sample.accel_y_mg} mg)")
            self.accel_z_var.set(f"{sample.accel_z_g:+.3f} g ({sample.accel_z_mg} mg)")
            self.gyro_x_var.set(f"{sample.gyro_x_dps:+.1f} dps")
            self.gyro_y_var.set(f"{sample.gyro_y_dps:+.1f} dps")
            self.gyro_z_var.set(f"{sample.gyro_z_dps:+.1f} dps")

        if semg_frame_item is not None:
            frame, utc_ts = semg_frame_item
            self._semg_packets_count = semg_count
            if self._is_recording:
                self.status_var.set("Recording (Dual)")
            self.semg_packets_var.set(str(semg_count))
            self.semg_last_utc_var.set(utc_ts)
            self.semg_timestamp_var.set(f"{frame.timestamp_ms}")
            self.semg_accel_var.set(", ".join(str(v) for v in frame.accel_xyz))
            self.semg_gyro_var.set(", ".join(str(v) for v in frame.gyro_xyz))
            self.semg_angles_var.set(", ".join(str(v) for v in frame.angles_pry))
            self.semg_battery_var.set(f"{frame.battery_level}%")
            if frame.samples:
                last_sample = frame.samples[-1]
                for idx, val in enumerate(last_sample.channels[:SEMG_CHANNEL_COUNT]):
                    self.semg_channel_vars[idx].set(f"{val:d}")
                    if idx < len(self._inline_semg_bars):
                        self._inline_semg_bars[idx]["value"] = _semg_bar_value(val)
        elif semg_sample_item is not None:
            semg_sample, utc_ts = semg_sample_item
            self._semg_packets_count = semg_count
            if self._is_recording:
                self.status_var.set("Recording (Dual)")
            self.semg_packets_var.set(str(semg_count))
            self.semg_last_utc_var.set(utc_ts)
            for idx, val in enumerate(semg_sample.channels[:SEMG_CHANNEL_COUNT]):
                self.semg_channel_vars[idx].set(f"{val:+d}")
                if idx < len(self._inline_semg_bars):
                    self._inline_semg_bars[idx]["value"] = _semg_bar_value(val)

    def _poll_queue(self) -> None:
        while True:
            try:
                msg = self._ui_queue.get_nowait()
            except queue.Empty:
                break
            self.handle_ui_message(msg)
        self._flush_live_snapshots()
        self.root.after(50, self._poll_queue)

    def _on_close(self) -> None:
        if self._is_recording:
            self.stop_recording()
        if self._inference is not None:
            self._inference.stop(timeout=0.5)
        if self._live_demo_dir is not None:
            shutil.rmtree(self._live_demo_dir, ignore_errors=True)
        self.root.destroy()


def main() -> int:
    """Launch the Tkinter desktop GUI."""
    root = tk.Tk()
    SawtCollectorApp(root)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
