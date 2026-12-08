# Sawt PC BLE Data Collector (`XIAO-IMU` Prototype)

A minimal Python 3.10+ command-line tool using [Bleak](https://github.com/hbldh/bleak) to scan for the Sawt `XIAO-IMU` prototype armband, subscribe to 6-axis IMU BLE notifications, decode the 12-byte little-endian payload, and save each session to CSV and JSON metadata.

> **Scope:** IMU-only prototype collector (`xiao-imu-proto-v0`). The sEMG BLE GATT contract is not yet specified under `contracts/ble/` and is intentionally not implemented or invented here.

---

## BLE Contract Implemented (`xiao-imu-proto-v0`)

Matches the current Seeed XIAO nRF52840 Sense `ArduinoBLE` sketch:

- **Advertised Name:** `XIAO-IMU` (scanner matches `XIAO-IMU` / `Sawt` prefixes or the service UUID)
- **Service UUID:** `19B10000-E8F2-537E-4F6C-D104768A1214`
- **Characteristic UUID:** `19B10001-E8F2-537E-4F6C-D104768A1214` (`read`, `notify`)
- **Payload (12 bytes, little-endian `<6h`):**
  1. `accel_x_mg` (`int16`, mg)
  2. `accel_y_mg` (`int16`, mg)
  3. `accel_z_mg` (`int16`, mg)
  4. `gyro_x_deci_dps` (`int16`, 0.1 deg/s)
  5. `gyro_y_deci_dps` (`int16`, 0.1 deg/s)
  6. `gyro_z_deci_dps` (`int16`, 0.1 deg/s)

---

## Installation

Requires **Python 3.10+**.

```powershell
cd tools/ble-collector
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -e ".[dev]"
```

On macOS / Linux:

```bash
cd tools/ble-collector
python3 -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
```

---

## Usage

### 1. Scan for Devices

```bash
sawt-ble-collector scan
```

To show all nearby BLE devices (not just `XIAO-IMU` / `Sawt`):

```bash
sawt-ble-collector scan --all --timeout 8
```

### 2. Collect a Session

Auto-select when a single `XIAO-IMU` / `Sawt` device is advertising, or select explicitly by advertised name or BLE address:

```bash
# Collect until Ctrl+C (cleanly stops notify, disconnects, flushes CSV, writes metadata.json)
sawt-ble-collector collect --device XIAO-IMU --output-dir ./sessions

# Dataset collection: organizes into ./sessions/<sentence_id>/<P01>/take-01_<UTC>_<id>/
# with auto-incremented Take # and updates ./sessions/index.csv
sawt-ble-collector collect --device XIAO-IMU --output-dir ./sessions --duration 10 --sentence-id esl-001 --sentence "السلام عليكم" --gloss SALAM_ALAYKUM --participant 1 --auto-take

# Mark a take as discarded (without deleting files) or valid in metadata.json & index.csv
sawt-ble-collector quality ./sessions/esl-001/P01/take-01_... --status discarded

# Or specify an explicit sample name (saves to ./sessions/salam_take1/salam_take1_imu.csv)
sawt-ble-collector collect --device XIAO-IMU --output-dir ./sessions --duration 10 --sample-name salam_take1

# Attach or update a sentence label on an already-recorded session folder
sawt-ble-collector label ./sessions/session_20261121T103053Z_f32bf306 --sentence-id esl-001 --sentence "السلام عليكم" --take 1
```

You can also invoke via `python -m sawt_ble_collector ...`.

### 3. Launch the Desktop GUI

A built-in Tkinter desktop interface (no extra dependencies) lets you scan, toggle `--simulate`, select a device, choose an output folder, start/stop recordings, and watch live IMU readings:

```bash
sawt-ble-collector gui
# or
sawt-ble-collector-gui
```

### 4. Verify Without Hardware (Built-In GATT Server Simulator)

Because Bleak is a BLE central library only (and Windows cannot loop back a local GATT peripheral to a central on the same adapter), the tool includes an in-process `XIAO-IMU` GATT server simulator matching the `ArduinoBLE` sketch:

```bash
# Scan for both IMU and SEMG PRO devices (or use --semg for SEMG-first sorting)
sawt-ble-collector scan
sawt-ble-collector scan --semg

# Dual-sensor simulated recording (IMU + 8-channel SEMG PRO placeholder)
sawt-ble-collector collect --simulate --dual --duration 3 --output-dir ./sessions --sentence-id esl-001 --participant 1 --auto-take
```

Simulated sessions set `"simulated": true` in `metadata.json` so they are never confused with real hardware recordings.

### 5. Live Sign Recognition (optional)

Section **4. Live Sign Recognition** of the GUI runs a sign model trained with `tools/esl-model` on the
packets while you record, and shows each recognised sign with its confidence and a bar per sign.

1. Install the model package into the same environment (once):
   ```powershell
   pip install -e ../esl-model
   ```
2. Train a model (see `tools/esl-model/README.md`), which writes `models/esl_model.joblib`.
3. In the GUI click **Load Model...** and pick that file, or start the GUI with the
   `SAWT_ESL_MODEL` environment variable set to its path to load it on start.
4. Leave **Recognise while recording** on and press **Start Recording**. Sign, then keep the hand still:
   the result appears about **2.3 s after the hand stops** (the model waits that long because some signs
   hold still mid-sign). While a sign is in progress the panel shows `…`. Results under 60% confidence
   are shown in grey with a `?`.
5. After **Stop**, the whole take is also classified once (as `sawt-esl predict` would) and logged.

Tick **Live demo (don't save takes)** to try the model without adding to the dataset: the recording
goes to a temporary folder that is deleted after Stop, and Keep / Discard stay off.

Without `esl` installed the collector works as before; loading a model logs how to install it.
Recognition runs in its own thread: the BLE callbacks only queue packets for it, so a slow model
cannot drop packets. Code: `src/sawt_ble_collector/inference.py`.

---

## Output Files & Naming Convention

By default (`--organize-by flat` with no custom name or label), each run creates `<output-dir>/session_<YYYYMMDDTHHMMSSZ>_<8-hex>/imu_packets.csv` + `metadata.json`.

For structured dataset collection, recordings are organized consistently under `<output-dir>`:
- **Dataset hierarchy:** `<output-dir>/<sentence_id_or_unlabeled>/<P01_or_session>/take-<NN>_<UTC>_<8-hex>/<sentence_id>_<P01>_take-<NN>_imu.csv`, auto-incrementing `Take #` (`--auto-take`) and maintaining `<output-dir>/index.csv` with `quality_status` (`pending`, `valid`, or `discarded`).
- **Sentence Prompt Lists (`sentences.example.json`):** Load a `.json` or `.csv` prompt list in the GUI (`Load Prompts...`) to step through target sentences with **Next Sentence**.
- **Custom sample name (`--sample-name <name>`):** Overrides the folder/CSV name with `<sanitized_name>/<sanitized_name>_imu.csv` (automatically appending `_02`, `_03`, ... if the folder already exists so recordings are never overwritten).

### `imu_packets.csv` (or `<sample_name>_imu.csv`)

Columns:
- `host_receive_utc`: ISO-8601 UTC timestamp recorded on the PC when the BLE notification arrived.
- `host_receive_monotonic_ns`: Host `time.monotonic_ns()` value recorded on notification arrival.
- `accel_x_mg`, `accel_y_mg`, `accel_z_mg`: Raw signed `int16` accelerometer values in `mg`.
- `gyro_x_deci_dps`, `gyro_y_deci_dps`, `gyro_z_deci_dps`: Raw signed `int16` gyroscope values in `0.1 deg/s`.
- `accel_x_g`, `accel_y_g`, `accel_z_g`: Converted acceleration in `g` (`raw / 1000.0`).
- `gyro_x_dps`, `gyro_y_dps`, `gyro_z_dps`: Converted angular velocity in `deg/s` (`raw / 10.0`).

### `metadata.json`

Records:
- `contract_version` (`"xiao-imu-proto-v0"`)
- `modality` (`"imu_only"`), `modality_note`, and `timing_note`
- `service_uuid` and `characteristic_uuid`
- `device` (`name` and `address`, when available)
- `firmware_version` (read from standard BLE DIS `0x2A26` **only** if exposed by the device; otherwise `null`)
- `session_start_utc`, `session_end_utc`
- `packets_received`, `malformed_packets_dropped`
- `simulated` (`true` or `false`)

**Privacy:** This collector does not prompt for, collect, or store participant names or other direct personal identifiers.

---

## Running Tests

```bash
pytest -v
```

Tests cover pure-Python 12-byte decoding, signed `int16` boundary values, malformed packet lengths, unit conversions, session CSV/metadata output, and end-to-end collection against the in-process `XIAO-IMU` GATT server simulator (including malformed packet rejection).

`tests/test_inference.py` covers live sign recognition (adapters from BLE packets, a synthetic stream through a small trained model, the GUI panel, and a simulated live-demo recording). It is skipped when `esl` (`tools/esl-model`) is not installed.

---

## Limitations

1. **No device timestamp or sequence number:** Current firmware packets contain only the 12 bytes of IMU readings. Timestamps in `imu_packets.csv` are **host-side BLE receive times**, not sensor sample times. Exact sample timing and BLE packet loss cannot be determined from these recordings.
2. **Best-effort ~10 Hz cadence:** The current sketch uses `delay(100)` (~100 ms), so actual inter-packet arrival intervals will jitter due to firmware loop overhead and OS BLE scheduling.
3. **IMU-only:** The sEMG BLE contract is not defined yet; no EMG channels are collected.
4. **Firmware version:** The current sketch does not expose the standard BLE Device Information Service (`0x180A` / `0x2A26`), so `firmware_version` is recorded as `null`.

---

## Troubleshooting

- **No devices found during `scan`:**
  - Confirm Bluetooth is enabled on the PC and the XIAO board is powered and advertising (`Advertising as XIAO-IMU` on serial monitor).
  - BLE peripherals typically accept only one central connection at a time—make sure the board is not already connected to a phone or another BLE app (e.g. nRF Connect).
  - Run `sawt-ble-collector scan --all` to check whether the device appears under a different name or address.
- **Configured service or characteristic not found:**
  - Verify the firmware is flashed with UUIDs `19B10000-E8F2-537E-4F6C-D104768A1214` / `19B10001-E8F2-537E-4F6C-D104768A1214`, or override them with `--service-uuid` and `--char-uuid`.
- **`Dropping malformed BLE packet` warnings:**
  - The collector strictly requires 12-byte notifications. Malformed packets are logged with a warning, counted in `malformed_packets_dropped`, and skipped while collection continues.
- **Windows Bluetooth permissions / stuck connections:**
  - If Windows fails to reconnect after an abrupt disconnect, toggle Bluetooth off/on or power-cycle the XIAO board so Windows clears its GATT cache.
