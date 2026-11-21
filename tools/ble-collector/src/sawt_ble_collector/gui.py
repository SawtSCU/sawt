"""Built-in Tkinter desktop GUI for the Sawt PC BLE data collector.

Provides a zero-dependency interface to scan for Sawt / XIAO-IMU devices (or
use the built-in GATT simulator), start/stop recordings, monitor live 6-axis
IMU readings, and inspect session output paths.
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from pathlib import Path
import queue
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, scrolledtext, ttk
from typing import Any

from sawt_ble_collector.ble_client import (
    CollectionSummary,
    DiscoveredDevice,
    collect_from_client,
    collect_session,
    is_sawt_device,
    scan_devices,
)
from sawt_ble_collector.protocol import (
    CONTRACT_VERSION,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
)
from sawt_ble_collector.prompts import PromptSentence, load_prompt_list
from sawt_ble_collector.simulator import (
    SIMULATED_DEVICE_ADDRESS,
    SIMULATED_DEVICE_NAME,
    SimulatedXiaoImuGattServer,
)
from sawt_ble_collector.storage import (
    OrganizeBy,
    QualityStatus,
    SigningLabel,
    next_take_number,
    update_session_label,
    update_session_quality,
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
) -> str:
    """Format a DiscoveredDevice for display in the GUI device selector."""
    name = device.name.strip() if device.name and device.name.strip() else "Unnamed"
    rssi = f"{device.rssi} dBm" if device.rssi is not None else "N/A"
    prefix = (
        "★ "
        if is_sawt_device(device.name, device.service_uuids, service_uuid=service_uuid)
        else ""
    )
    return f"{prefix}{name} ({device.address}) [{rssi}]"


class SawtCollectorApp:
    """Tkinter application controller for the Sawt XIAO-IMU BLE collector."""

    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title(f"Sawt PC BLE Collector ({CONTRACT_VERSION})")
        self.root.minsize(720, 560)

        self._ui_queue: queue.Queue[UiMessage] = queue.Queue()
        self._devices: list[DiscoveredDevice] = []
        self._prompts: list[PromptSentence] = []
        self._last_session_dir: Path | None = None
        self._worker_thread: threading.Thread | None = None
        self._worker_loop: asyncio.AbstractEventLoop | None = None
        self._stop_event: asyncio.Event | None = None
        self._is_busy = False
        self._is_recording = False
        self._packets_count = 0
        self._malformed_count = 0

        # Tk variables
        self.simulate_var = tk.BooleanVar(value=False)
        self.include_all_var = tk.BooleanVar(value=True)
        self.hide_unnamed_var = tk.BooleanVar(value=True)
        self.device_var = tk.StringVar(value="")
        self.output_dir_var = tk.StringVar(value=str(Path("sessions")))
        self.duration_var = tk.StringVar(value="")
        self.sample_name_var = tk.StringVar(value="")
        self.organize_by_var = tk.StringVar(value="dataset")
        self.prompt_var = tk.StringVar(value="")
        self.participant_var = tk.StringVar(value="P01")
        self.wearing_var = tk.StringVar(value="W01")
        self.auto_take_var = tk.BooleanVar(value=True)
        self.sentence_id_var = tk.StringVar(value="")
        self.sentence_text_var = tk.StringVar(value="")
        self.gloss_var = tk.StringVar(value="")
        self.take_var = tk.StringVar(value="")
        self.last_quality_var = tk.StringVar(value="—")

        self.status_var = tk.StringVar(value="Idle")
        self.packets_var = tk.StringVar(value="0")
        self.malformed_var = tk.StringVar(value="0")
        self.last_utc_var = tk.StringVar(value="—")

        self.accel_x_var = tk.StringVar(value="—")
        self.accel_y_var = tk.StringVar(value="—")
        self.accel_z_var = tk.StringVar(value="—")
        self.gyro_x_var = tk.StringVar(value="—")
        self.gyro_y_var = tk.StringVar(value="—")
        self.gyro_z_var = tk.StringVar(value="—")

        self._build_ui()
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        self.root.after(50, self._poll_queue)

    def _build_ui(self) -> None:
        outer = ttk.Frame(self.root, padding=12)
        outer.pack(fill=tk.BOTH, expand=True)

        # Honest scope/timing notice
        notice = ttk.Label(
            outer,
            text=(
                "IMU-only prototype (xiao-imu-proto-v0). Timestamps are host-side BLE "
                "receive times; firmware sends no device timestamp or sequence number."
            ),
            wraplength=680,
            foreground="#444444",
        )
        notice.pack(fill=tk.X, pady=(0, 8))

        # 1. Device & Scan frame
        scan_frame = ttk.LabelFrame(outer, text="1. BLE Device", padding=10)
        scan_frame.pack(fill=tk.X, pady=(0, 8))

        row1 = ttk.Frame(scan_frame)
        row1.pack(fill=tk.X, pady=(0, 6))

        self.scan_btn = ttk.Button(row1, text="Scan", command=self.start_scan)
        self.scan_btn.pack(side=tk.LEFT)

        self.sim_check = ttk.Checkbutton(
            row1,
            text="Simulate (XIAO-IMU)",
            variable=self.simulate_var,
        )
        self.sim_check.pack(side=tk.LEFT, padx=(12, 0))

        self.all_check = ttk.Checkbutton(
            row1,
            text="Include all BLE devices",
            variable=self.include_all_var,
        )
        self.all_check.pack(side=tk.LEFT, padx=(12, 0))

        self.hide_unnamed_check = ttk.Checkbutton(
            row1,
            text="Hide unnamed",
            variable=self.hide_unnamed_var,
        )
        self.hide_unnamed_check.pack(side=tk.LEFT, padx=(12, 0))

        row2 = ttk.Frame(scan_frame)
        row2.pack(fill=tk.X)
        ttk.Label(row2, text="Device:").pack(side=tk.LEFT)
        self.device_combo = ttk.Combobox(
            row2,
            textvariable=self.device_var,
            state="normal",
        )
        self.device_combo.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 0))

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

        org_row = ttk.Frame(rec_frame)
        org_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(org_row, text="Sample Name (optional):").pack(side=tk.LEFT)
        self.sample_name_entry = ttk.Entry(
            org_row, textvariable=self.sample_name_var
        )
        self.sample_name_entry.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(8, 12))
        ttk.Label(org_row, text="Organize By:").pack(side=tk.LEFT)
        self.organize_combo = ttk.Combobox(
            org_row,
            textvariable=self.organize_by_var,
            values=("dataset", "sentence", "flat"),
            state="readonly",
            width=10,
        )
        self.organize_combo.pack(side=tk.LEFT, padx=(6, 0))

        ctrl_row = ttk.Frame(rec_frame)
        ctrl_row.pack(fill=tk.X)
        ttk.Label(ctrl_row, text="Duration (s, optional):").pack(side=tk.LEFT)
        self.duration_entry = ttk.Entry(
            ctrl_row, textvariable=self.duration_var, width=10
        )
        self.duration_entry.pack(side=tk.LEFT, padx=(8, 16))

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
        ttk.Label(ctrl_row, textvariable=self.last_quality_var).pack(
            side=tk.RIGHT, padx=(0, 8)
        )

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
        ttk.Label(lbl_row1, text="Participant (Anon):").pack(side=tk.LEFT)
        self.participant_entry = ttk.Entry(
            lbl_row1, textvariable=self.participant_var, width=8
        )
        self.participant_entry.pack(side=tk.LEFT, padx=(6, 10))

        ttk.Label(lbl_row1, text="Wearing:").pack(side=tk.LEFT)
        self.wearing_entry = ttk.Entry(
            lbl_row1, textvariable=self.wearing_var, width=7
        )
        self.wearing_entry.pack(side=tk.LEFT, padx=(6, 10))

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
        self.sentence_text_entry.pack(side=tk.LEFT, fill=tk.X, expand=True, padx=(6, 8))
        self.attach_label_btn = ttk.Button(
            lbl_row2,
            text="Attach to Existing Session...",
            command=self._attach_label_to_existing,
        )
        self.attach_label_btn.pack(side=tk.RIGHT)

        # 3. Live IMU Telemetry frame
        live_frame = ttk.LabelFrame(outer, text="3. Live IMU Readout", padding=10)
        live_frame.pack(fill=tk.X, pady=(0, 8))

        stats_row = ttk.Frame(live_frame)
        stats_row.pack(fill=tk.X, pady=(0, 6))
        ttk.Label(stats_row, text="Status:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.status_var, width=22).pack(
            side=tk.LEFT, padx=(4, 12)
        )
        ttk.Label(stats_row, text="Packets:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.packets_var, width=8).pack(
            side=tk.LEFT, padx=(4, 12)
        )
        ttk.Label(stats_row, text="Malformed:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.malformed_var, width=6).pack(
            side=tk.LEFT, padx=(4, 12)
        )
        ttk.Label(stats_row, text="Last UTC:").pack(side=tk.LEFT)
        ttk.Label(stats_row, textvariable=self.last_utc_var).pack(
            side=tk.LEFT, padx=(4, 0)
        )

        grid = ttk.Frame(live_frame)
        grid.pack(fill=tk.X)
        for col in range(6):
            grid.columnconfigure(col, weight=1)

        ttk.Label(grid, text="Accel X:").grid(row=0, column=0, sticky=tk.W)
        ttk.Label(grid, textvariable=self.accel_x_var).grid(row=0, column=1, sticky=tk.W)
        ttk.Label(grid, text="Accel Y:").grid(row=0, column=2, sticky=tk.W)
        ttk.Label(grid, textvariable=self.accel_y_var).grid(row=0, column=3, sticky=tk.W)
        ttk.Label(grid, text="Accel Z:").grid(row=0, column=4, sticky=tk.W)
        ttk.Label(grid, textvariable=self.accel_z_var).grid(row=0, column=5, sticky=tk.W)

        ttk.Label(grid, text="Gyro X:").grid(row=1, column=0, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.gyro_x_var).grid(
            row=1, column=1, sticky=tk.W, pady=(4, 0)
        )
        ttk.Label(grid, text="Gyro Y:").grid(row=1, column=2, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.gyro_y_var).grid(
            row=1, column=3, sticky=tk.W, pady=(4, 0)
        )
        ttk.Label(grid, text="Gyro Z:").grid(row=1, column=4, sticky=tk.W, pady=(4, 0))
        ttk.Label(grid, textvariable=self.gyro_z_var).grid(
            row=1, column=5, sticky=tk.W, pady=(4, 0)
        )

        # 4. Activity Log
        log_frame = ttk.LabelFrame(outer, text="4. Activity Log", padding=8)
        log_frame.pack(fill=tk.BOTH, expand=True)

        self.log_text = scrolledtext.ScrolledText(
            log_frame, height=9, state=tk.DISABLED, wrap=tk.WORD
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
        self.all_check.configure(state=idle_state)
        self.hide_unnamed_check.configure(state=idle_state)
        self.device_combo.configure(state=idle_state)
        self.output_entry.configure(state=idle_state)
        self.browse_btn.configure(state=idle_state)
        self.duration_entry.configure(state=idle_state)
        self.sample_name_entry.configure(state=idle_state)
        self.organize_combo.configure(state="disabled" if busy else "readonly")
        self.load_prompts_btn.configure(state=idle_state)
        self.prompt_combo.configure(state="disabled" if busy else "readonly")
        self.prev_prompt_btn.configure(state=idle_state)
        self.next_prompt_btn.configure(state=idle_state)
        self.participant_entry.configure(state=idle_state)
        self.wearing_entry.configure(state=idle_state)
        self.sentence_id_entry.configure(state=idle_state)
        self.sentence_text_entry.configure(state=idle_state)
        self.gloss_entry.configure(state=idle_state)
        self.take_entry.configure(state=idle_state)
        self.auto_take_check.configure(state=idle_state)
        self.attach_label_btn.configure(state=idle_state)
        self.start_btn.configure(state=idle_state)
        self.stop_btn.configure(state=tk.NORMAL if recording else tk.DISABLED)
        has_last = (not busy) and (self._last_session_dir is not None)
        self.keep_btn.configure(state=tk.NORMAL if has_last else tk.DISABLED)
        self.discard_btn.configure(state=tk.NORMAL if has_last else tk.DISABLED)

    def _refresh_auto_take(self) -> None:
        if not self.auto_take_var.get():
            return
        output_dir = Path(self.output_dir_var.get().strip() or "sessions")
        organize_by = self._current_organize_by()
        next_t = next_take_number(
            output_dir,
            sentence_id=self.sentence_id_var.get().strip() or None,
            gloss=self.gloss_var.get().strip() or None,
            participant_code=self.participant_var.get().strip() or None,
            wearing_session=self.wearing_var.get().strip() or None,
            organize_by=organize_by,
        )
        self.take_var.set(str(next_t))

    def _current_organize_by(self) -> OrganizeBy:
        val = self.organize_by_var.get()
        if val == "dataset":
            return "dataset"
        if val == "sentence":
            return "sentence"
        return "flat"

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
        self.last_quality_var.set(status.upper())
        self._append_log(f"Marked {self._last_session_dir.name} as {status}.")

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
                participant_code=self.participant_var.get().strip() or None,
                wearing_session=self.wearing_var.get().strip() or None,
                organize_by=self._current_organize_by(),
            )
            self.take_var.set(str(take_val))

        return SigningLabel.from_inputs(
            sentence_text=self.sentence_text_var.get(),
            sentence_id=self.sentence_id_var.get(),
            gloss=self.gloss_var.get(),
            participant_code=self.participant_var.get(),
            wearing_session=self.wearing_var.get(),
            take=take_val,
        )

    def _attach_label_to_existing(self) -> None:
        try:
            label = self.current_signing_label()
        except ValueError as exc:
            messagebox.showerror("Invalid Take", str(exc))
            return
        if label is None:
            messagebox.showwarning(
                "Empty Label",
                "Enter at least one of Sentence ID, Sentence Text, or Gloss first.",
            )
            return

        chosen = filedialog.askdirectory(
            title="Select Existing Session Folder (session_*)",
            initialdir=self.output_dir_var.get() or ".",
        )
        if not chosen:
            return

        try:
            update_session_label(Path(chosen), label)
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("Attach Label Failed", str(exc))
            return

        self._append_log(f"Updated signing_label in {Path(chosen) / 'metadata.json'}")

    def _selected_device_query(self) -> str | None:
        raw = self.device_var.get().strip()
        if not raw:
            return None
        for dev in self._devices:
            if format_device_label(dev) == raw:
                return dev.address
        return raw

    def start_scan(self) -> None:
        if self._is_busy:
            return
        self._set_controls_state(busy=True, recording=False)
        self.status_var.set("Scanning...")
        simulate = self.simulate_var.get()
        include_all = self.include_all_var.get()
        hide_unnamed = self.hide_unnamed_var.get()
        self._append_log(
            "Scanning (simulated)..." if simulate else "Scanning for BLE devices..."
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
                        )
                    ]
                else:
                    devices = loop.run_until_complete(
                        scan_devices(
                            timeout=5.0,
                            include_all=include_all,
                            hide_unnamed=hide_unnamed,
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

        raw_duration = self.duration_var.get().strip()
        duration_s: float | None = None
        if raw_duration:
            try:
                duration_s = float(raw_duration)
                if duration_s <= 0:
                    raise ValueError
            except ValueError:
                messagebox.showerror(
                    "Invalid Duration", "Duration must be a positive number of seconds."
                )
                return

        output_dir = Path(self.output_dir_var.get().strip() or "sessions")
        device_query = self._selected_device_query()
        simulate = self.simulate_var.get()
        sample_name = self.sample_name_var.get().strip() or None
        organize_by = self._current_organize_by()
        try:
            signing_label = self.current_signing_label(resolve_auto_take=True)
        except ValueError:
            messagebox.showerror(
                "Invalid Take", "Take # must be a positive integer."
            )
            return

        self._packets_count = 0
        self._malformed_count = 0
        self.packets_var.set("0")
        self.malformed_var.set("0")
        self.last_utc_var.set("—")
        self._set_controls_state(busy=True, recording=True)
        self.status_var.set("Connecting...")
        self._append_log(
            f"Starting {'simulated ' if simulate else ''}recording to {output_dir}..."
        )

        def _on_sample(sample: ImuSample, utc_ts: str, _mono_ns: int) -> None:
            self._ui_queue.put(UiMessage("sample", (sample, utc_ts)))

        def _on_malformed(reason: str) -> None:
            self._ui_queue.put(UiMessage("malformed", reason))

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
                    ) as server:
                        return await collect_from_client(
                            server,
                            output_dir=output_dir,
                            service_uuid=DEFAULT_SERVICE_UUID,
                            char_uuid=DEFAULT_IMU_CHAR_UUID,
                            device_name=server.name,
                            device_address=server.address,
                            duration_s=duration_s,
                            stop_event=stop_event,
                            simulated=True,
                            signing_label=signing_label,
                            sample_name=sample_name,
                            organize_by=organize_by,
                            on_sample=_on_sample,
                            on_malformed=_on_malformed,
                        )
                return await collect_session(
                    device_query=device_query,
                    output_dir=output_dir,
                    duration_s=duration_s,
                    stop_event=stop_event,
                    signing_label=signing_label,
                    sample_name=sample_name,
                    organize_by=organize_by,
                    on_sample=_on_sample,
                    on_malformed=_on_malformed,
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
            self._devices = devices
            labels = [format_device_label(d) for d in devices]
            self.device_combo["values"] = labels
            if labels:
                self.device_var.set(labels[0])
                self._append_log(f"Found {len(labels)} device(s).")
            else:
                self.device_var.set("")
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
            self._append_log(f"WARNING: Dropped malformed packet: {msg.payload}")

        elif msg.kind == "record_done":
            summary: CollectionSummary = msg.payload
            self._last_session_dir = summary.session_dir
            self.last_quality_var.set("VALID")
            self.status_var.set("Idle")
            self._set_controls_state(busy=False, recording=False)
            self._refresh_auto_take()
            self._append_log(
                f"Saved {summary.packets_received} packet(s) to {summary.session_dir}"
            )

        elif msg.kind == "error":
            self.status_var.set("Error")
            self._set_controls_state(busy=False, recording=False)
            self._append_log(f"ERROR: {msg.payload}")

    def _poll_queue(self) -> None:
        while True:
            try:
                msg = self._ui_queue.get_nowait()
            except queue.Empty:
                break
            self.handle_ui_message(msg)
        self.root.after(50, self._poll_queue)

    def _on_close(self) -> None:
        if self._is_recording:
            self.stop_recording()
        self.root.destroy()


def main() -> int:
    """Launch the Tkinter desktop GUI."""
    root = tk.Tk()
    SawtCollectorApp(root)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
