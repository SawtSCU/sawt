# Sawt PC BLE Data Collector (`XIAO-IMU` + `SEMG PRO BT-11`)

A Python 3.10+ **Tkinter desktop GUI application** using [Bleak](https://github.com/hbldh/bleak) to scan for and record simultaneously from the Sawt **`XIAO-IMU`** 6-axis IMU armband and the 8-channel **`SEMG PRO BT-11`** armband, with an in-process GATT simulator for testing without hardware and optional live sign recognition via `tools/esl-model`.

---

## BLE Contracts Implemented

### 1. `XIAO-IMU` (`xiao-imu-proto-v0`)

Matches the Seeed XIAO nRF52840 Sense `ArduinoBLE` sketch:

- **Advertised Name:** `XIAO-IMU` (scanner prioritizes names starting with `XIAO-IMU` / `Sawt` or advertising the service UUID)
- **Service UUID:** `19B10000-E8F2-537E-4F6C-D104768A1214`
- **Characteristic UUID:** `19B10001-E8F2-537E-4F6C-D104768A1214` (`read`, `notify`)
- **Payload (12 bytes, little-endian `<6h`):**
  1. `accel_x_mg` (`int16`, mg)
  2. `accel_y_mg` (`int16`, mg)
  3. `accel_z_mg` (`int16`, mg)
  4. `gyro_x_deci_dps` (`int16`, 0.1 deg/s)
  5. `gyro_y_deci_dps` (`int16`, 0.1 deg/s)
  6. `gyro_z_deci_dps` (`int16`, 0.1 deg/s)

### 2. `SEMG PRO BT-11` (`semg-pro-bt11-v1`)

Matches the BT-11(BLE) HEX protocol (98-byte frames):

- **Advertised Name:** `BT-11(BLE)` (scanner prioritizes names containing `bt-11`, `semg`, `emg`, `armband`, or `sawt`, or advertising service `0xFFE0`)
- **Service UUID:** `0000FFE0-0000-1000-8000-00805F9B34FB`
- **Characteristic UUID:** `0000FFE2-0000-1000-8000-00805F9B34FB` (`write`, `notify`)
- **Frame Layout (98 bytes):**
  - `[0:2]`: Header `0xAA 0xAA`
  - `[2]`: Length `0x5F` (95)
  - `[3:7]`: `timestamp_ms` (big-endian `uint32`)
  - `[7:10]`: `accel_xyz` (3 × `uint8`)
  - `[10:13]`: `gyro_xyz` (3 × `uint8`)
  - `[13:16]`: `angles_pry` (3 × `uint8`, pitch/roll/yaw)
  - `[16:96]`: 10 sEMG sample groups × 8 channels (`uint8` `0..255`)
  - `[96]`: `battery_level` (`uint8`, %)
  - `[97]`: Footer `0x55`

---

## Installation & Running the GUI

Requires **Python 3.10+** (with Tkinter, included in standard Windows/macOS Python installers; on Debian/Ubuntu install `python3-tk` if needed).

### Windows (PowerShell)

```powershell
cd tools/ble-collector
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -e ".[dev]"
```

### macOS / Linux

```bash
cd tools/ble-collector
python3 -m venv .venv
source .venv/bin/activate
pip install -e ".[dev]"
```

### Launch the Desktop GUI

With the virtual environment activated, launch the GUI using any of:

```powershell
sawt-ble-collector
# or
sawt-ble-collector-gui
# or
python -m sawt_ble_collector
```

---

## How to Use the GUI

### 1. BLE Devices (IMU + 8-Ch SEMG PRO Required)

1. Power on both the `XIAO-IMU` board and the `SEMG PRO BT-11` armband (switch the BT-11 into HEX streaming mode if required by your firmware).
2. Click **Scan Both** to discover nearby BLE peripherals. Matching devices are marked with `★` and pre-selected in **IMU Device** and **SEMG PRO Device**.
3. **Testing without hardware:** Tick **Simulate (IMU + sEMG)** and click **Scan Both** (or go straight to **Start Recording**). The built-in in-process GATT simulator streams synthetic `XIAO-IMU` packets and 98-byte `BT-11(BLE)` frames and marks `"simulated": true` in `metadata.json`.

### 2. Session Recording & 2b. Dataset Prompts, Signer & Sentence Label

1. **Output Dir:** Choose where sessions are saved (defaults to `./sessions`, or click **Browse...**).
2. **Folder Structure:** Choose between:
   - `Sentence > Person > Takes` (default)
   - `Person > Sentence > Takes`
3. **Prompts (optional):** Click **Load Prompts...** to load a `.json` or `.csv` prompt list (see `sentences.example.json`) and step through sentences with **Prev** / **Next Sentence**.
4. **Participant & Label:**
   - Set **Person #** (e.g., `1` → `P01`) or click **Profiles...** to view/add participant profiles saved to `<output-dir>/persons.csv`.
   - Set **Sentence ID**, **Gloss**, **Sentence Text**, and **Take #** (keep **Auto** checked to increment take numbers automatically).
5. **Record & Review:**
   - Click **Start Recording** to connect to both devices and begin writing CSVs.
   - Click **Stop** to end the session, flush CSVs, write `metadata.json`, and update `index.csv`.
   - Use **Keep (Valid)** or **Discard** to set `quality_status` (`valid` or `discarded`) in `metadata.json` and `index.csv` without deleting files.

### 3 & 3b. Live IMU & 8-Ch sEMG Readout

- **3. Live IMU Readout:** Displays connection status, received/bad packet counts, last UTC timestamp, and live 6-axis `Accel` (`g` / `mg`) and `Gyro` (`dps`) values.
- **3b. Live 8-Ch sEMG Readout (BT-11):** Displays sEMG sample count, bad frame count, last UTC timestamp, `Dev ms`, `Battery`, `Accel`, `Gyro`, `Angles`, and live `CH1`–`CH8` progress bars.

### 4. Live Sign Recognition (Optional)

Section **4. Live Sign Recognition (ESL model)** runs a trained `tools/esl-model` classifier on incoming packets while recording:

1. Install the model package into the same virtual environment (once):
   ```powershell
   pip install -e ../esl-model
   ```
2. Train a model (see `tools/esl-model/README.md`), which writes `models/esl_model.joblib`.
3. In the GUI, click **Load Model...** and select that file (or set the `SAWT_ESL_MODEL` environment variable before launching to load it automatically).
4. Leave **Recognise while recording** checked and click **Start Recording**. Sign, then hold still: the prediction appears about **2.3 s after the hand stops** (showing `…` while in progress, and grey with `?` when confidence is below 60%).
5. After **Stop**, the whole take is also classified once (matching `sawt-esl predict`) and logged in **5. Activity Log**.

Tick **Live demo (don't save takes)** to try the model without saving to the dataset: the recording goes to a temporary directory that is deleted on **Stop**, and **Keep (Valid)** / **Discard** remain disabled.

---

## Output Files & Naming Convention

Recordings are organized under `<output-dir>` using the selected **Folder Structure**:
- **`Sentence > Person > Takes`:** `<output-dir>/<sentence_id_or_unlabeled>/<P01_or_session>/take-<NN>_<UTC>_<8-hex>/`
- **`Person > Sentence > Takes`:** `<output-dir>/<P01_or_session>/<sentence_id_or_unlabeled>/take-<NN>_<UTC>_<8-hex>/`

Each session folder contains:
- `<stem>_imu.csv` (or `imu_packets.csv` when unlabeled):
  - `host_receive_utc`, `host_receive_monotonic_ns`
  - `accel_x_mg`, `accel_y_mg`, `accel_z_mg`, `gyro_x_deci_dps`, `gyro_y_deci_dps`, `gyro_z_deci_dps`
  - `accel_x_g`, `accel_y_g`, `accel_z_g`, `gyro_x_dps`, `gyro_y_dps`, `gyro_z_dps`
- `semg_packets.csv`:
  - `host_receive_utc`, `host_receive_monotonic_ns`, `device_timestamp_ms`
  - `ch1`–`ch8`, `accel_x`, `accel_y`, `accel_z`, `gyro_x`, `gyro_y`, `gyro_z`, `pitch`, `roll`, `yaw`
- `metadata.json`: Contract versions, UUIDs, device names/addresses, firmware versions (if exposed via BLE DIS `0x2A26`), timestamps, packet/error counts, `quality_status`, `signing_label`, `simulated`, and column schemas.

At `<output-dir>` root:
- `index.csv`: Master index of recorded takes, file paths, labels, packet counts, and `quality_status` (`pending`, `valid`, or `discarded`).
- `persons.csv`: Optional participant profile registry managed via **Profiles...** (`participant_code`, `name`, `gender`, `height_cm`, `size_category`, `age`, timestamps). Session folders and `index.csv` reference participants only by their anonymous `P01` code.

---

## Running Tests

```powershell
pytest -v
```

Tests cover 12-byte IMU and 98-byte BT-11 sEMG packet decoding, unit conversions, prompt loading, session CSV/metadata/index/profile storage, GUI message handling, and end-to-end dual-sensor collection against the in-process GATT simulators.

`tests/test_inference.py` covers live sign recognition and is automatically skipped when `esl` (`tools/esl-model`) is not installed.

---

## Limitations

1. **No XIAO-IMU device timestamp or sequence number:** `XIAO-IMU` packets contain only the 12 bytes of IMU readings, so timestamps in `imu_packets.csv` are **host-side BLE receive times**. (`SEMG PRO BT-11` frames include `device_timestamp_ms` in addition to host receive times.)
2. **Best-effort ~10 Hz IMU cadence:** The current XIAO sketch uses `delay(100)`, so inter-packet arrival intervals jitter due to firmware loop overhead and OS BLE scheduling.
3. **XIAO-IMU firmware version:** The current XIAO sketch does not expose the standard BLE Device Information Service (`0x180A` / `0x2A26`), so `firmware_version` is recorded as `null`.

---

## Troubleshooting

- **No devices found after clicking `Scan Both`:**
  - Confirm Bluetooth is enabled on the PC and both devices are powered on and advertising.
  - BLE peripherals typically accept only one central connection at a time—disconnect any phone or BLE utility (e.g. nRF Connect).
  - Check the **IMU Device** and **SEMG PRO Device** dropdowns after scanning; all discovered BLE devices are listed even if they do not match the `★` prefix/UUID filter.
- **Configured service or characteristic not found:**
  - Verify the XIAO firmware uses UUIDs `19B10000-E8F2-537E-4F6C-D104768A1214` / `19B10001-E8F2-537E-4F6C-D104768A1214` and the BT-11 device exposes `0xFFE0` / `0xFFE2`.
- **Malformed packet warnings in the Activity Log:**
  - The collector strictly requires 12-byte IMU notifications and valid 98-byte `0xAA 0xAA ... 0x55` BT-11 frames. Malformed payloads are logged, counted under `Bad:`, recorded in `malformed_packets_dropped`, and skipped while collection continues.
- **Windows Bluetooth permissions / stuck connections:**
  - If Windows fails to reconnect after an abrupt disconnect, toggle Bluetooth off/on or power-cycle the sensors so Windows clears its GATT cache.
