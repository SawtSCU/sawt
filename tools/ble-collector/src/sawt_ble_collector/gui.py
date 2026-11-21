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
    scan_devices,
)
from sawt_ble_collector.protocol import (
    CONTRACT_VERSION,
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
    ImuSample,
)
from sawt_ble_collector.simulator import (
    SIMULATED_DEVICE_ADDRESS,
    SIMULATED_DEVICE_NAME,
    SimulatedXiaoImuGattServer,
)


@dataclass(frozen=True, slots=True)
class UiMessage:
    """Thread-safe message passed from background asyncio tasks to the Tk UI."""

    kind: str
    payload: Any = None


def format_device_label(device: DiscoveredDevice) -> str:
    """Format a DiscoveredDevice for display in the GUI device selector."""
    name = device.name or "<unnamed>"
    rssi = f"{device.rssi} dBm" if device.rssi is not None else "N/A"
    return f"{name} ({device.address}) [{rssi}]"


class SawtCollectorApp:
    """Tkinter application controller for the Sawt XIAO-IMU BLE collector."""

    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title(f"Sawt PC BLE Collector ({CONTRACT_VERSION})")
        self.root.minsize(720, 560)

        self._ui_queue: queue.Queue[UiMessage] = queue.Queue()
        self._devices: list[DiscoveredDevice] = []
        self._worker_thread: threading.Thread | None = None
        self._worker_loop: asyncio.AbstractEventLoop | None = None
        self._stop_event: asyncio.Event | None = None
        self._is_busy = False
        self._is_recording = False
        self._packets_count = 0
        self._malformed_count = 0

        # Tk variables
        self.simulate_var = tk.BooleanVar(value=False)
        self.include_all_var = tk.BooleanVar(value=False)
        self.device_var = tk.StringVar(value="")
        self.output_dir_var = tk.StringVar(value=str(Path("sessions")))
        self.duration_var = tk.StringVar(value="")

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
        self.device_combo.configure(state=idle_state)
        self.output_entry.configure(state=idle_state)
        self.browse_btn.configure(state=idle_state)
        self.duration_entry.configure(state=idle_state)
        self.start_btn.configure(state=idle_state)
        self.stop_btn.configure(state=tk.NORMAL if recording else tk.DISABLED)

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
                        scan_devices(timeout=5.0, include_all=include_all)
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
                            on_sample=_on_sample,
                            on_malformed=_on_malformed,
                        )
                return await collect_session(
                    device_query=device_query,
                    output_dir=output_dir,
                    duration_s=duration_s,
                    stop_event=stop_event,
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
            self.status_var.set("Idle")
            self._set_controls_state(busy=False, recording=False)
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
