# XIAO IMU 1 kHz BLE Protocol (`xiao-imu`)

Authoritative BLE wire contract for `xiao_imu_ble.ino` (Seeed XIAO nRF52840 Sense Plus, Seeed nRF52 mbed core, `ArduinoBLE`), shared across Firmware, PC Collector (`tools/ble-collector`), and Mobile (`apps/android`).

---

## 1. Overview

The device streams **1000 samples/s** of 6-axis IMU data (accelerometer + gyroscope), batched into multi-sample BLE notifications (~52–62 notifications/s, ~200–240 bytes each depending on negotiated ATT MTU).

- The legacy 12-byte single-sample characteristic (`19B10001-E8F2-537E-4F6C-D104768A1214`) is **not** used by this firmware.
- Collectors should prefer `19B10002-...` when present and fall back to `19B10001-...` only when connecting to legacy boards.

---

## 2. BLE Identifiers

| Item                | Value                                                     |
| ------------------- | --------------------------------------------------------- |
| Device Name         | `XIAO-IMU`                                                |
| Service UUID        | `19B10000-E8F2-537E-4F6C-D104768A1214`                    |
| Characteristic UUID | `19B10002-E8F2-537E-4F6C-D104768A1214` (`read`, `notify`) |

- The board streams **only while a central is subscribed** to notifications.
- All counters (`frame_ctr`, `first_idx`) reset to `0` on every subscribe.
- Always call `stop_notify` before `disconnect` so the board flushes its final frame and prints final statistics.

---

## 3. Frame Layout (Little-Endian)

Total length = `12 + 12 * N` bytes.

| Offset | Size     | Type           | Field       | Meaning                                                                        |
| ------ | -------- | -------------- | ----------- | ------------------------------------------------------------------------------ |
| 0      | 1        | `uint8`        | `magic`     | Always `0xA5`                                                                  |
| 1      | 1        | `uint8`        | `N`         | Samples in this frame (`1..19`). **`N = 0` is a probe frame: ignore as data.** |
| 2      | 2        | `uint16`       | `frame_ctr` | Increments by 1 per frame, wraps at 65536                                      |
| 4      | 4        | `uint32`       | `first_idx` | Sample index of sample 0 (1 kHz ticks since subscribe, wraps at $2^{32}$)      |
| 8      | 4        | `uint32`       | `t0_us`     | Board `micros()` at sample 0 (wraps every 71.6 min)                            |
| 12     | `12 * N` | `int16[6] × N` | `samples`   | `N` packed samples (`<6h`), 12 bytes each                                      |

- **Header struct:** `<BBHII` (12 bytes).
- **`N` varies dynamically** (selected on subscribe from usable payload, and shorter right before a skipped-tick gap). Never hardcode a frame length; always validate `magic == 0xA5` and `len(payload) == 12 + 12 * N` for `N >= 1`.
- **Probe frame (`N = 0`):** Sent once immediately on subscribe with `magic == 0xA5, N == 0`, length = usable payload (`MTU - 3`, up to 244 bytes). Collectors must ignore it as sample data (do not count as malformed) and log its length as `usable_payload_bytes`.

### Sample Layout (12 bytes, `<6h`)

| Index | Field             | Type    | Unit                         | Range     |
| ----- | ----------------- | ------- | ---------------------------- | --------- |
| 0     | `accel_x_mg`      | `int16` | milli-g (`mg`, ÷ 1000 = `g`) | ±2 g      |
| 1     | `accel_y_mg`      | `int16` | milli-g (`mg`, ÷ 1000 = `g`) | ±2 g      |
| 2     | `accel_z_mg`      | `int16` | milli-g (`mg`, ÷ 1000 = `g`) | ±2 g      |
| 3     | `gyro_x_deci_dps` | `int16` | 0.1 deg/s (÷ 10 = `dps`)     | ±2000 dps |
| 4     | `gyro_y_deci_dps` | `int16` | 0.1 deg/s (÷ 10 = `dps`)     | ±2000 dps |
| 5     | `gyro_z_deci_dps` | `int16` | 0.1 deg/s (÷ 10 = `dps`)     | ±2000 dps |

---

## 4. Timing Model

- Samples sit on an exact **1000 µs grid** of the board clock:
  - `sample_index(i) = first_idx + i`
  - `device_time_us(i) = unwrapped(t0_us) + i * 1000`
- The LSM6DS3TR-C runs at 1660 Hz ODR and the MCU reads the latest sample once every 1000 µs (average sample age ~0.3 ms, max ~0.6 ms).
- `t0_us` wraps every $2^{32}$ µs (~71.6 min) and must be unwrapped monotonically before use.

---

## 5. Loss Detection (Two Distinct Counters)

| Check                                  | Meaning                                                              |
| -------------------------------------- | -------------------------------------------------------------------- |
| `frame_ctr` jumps (`d_frame > 1`)      | `d_frame - 1` frame(s) lost on the BLE link or in the host/collector |
| `first_idx` jumps while `d_frame == 1` | Board skipped `d_idx` ticks (e.g., blocked waiting on radio)         |
| `first_idx` jumps while `d_frame > 1`  | `d_idx` samples were inside the lost BLE frame(s)                    |

A frame never spans an index gap (`flushFrame()` runs before `skipTicks()`), so a frame immediately before a gap may have fewer than the usual `N` samples.

---

## 6. Link Requirements

- Usable payload = `MTU - 3`. For `N = 16`, MTU must be ≥ 207; for `N = 19`, MTU ≥ 243. If `N < 14`, 1000 Hz will not fit comfortably on a 15 ms Windows connection interval.
- The board requests a 7.5 ms connection interval; Windows typically grants 15 ms (~66 connection events/s). Keeping `N >= 17` keeps frame rate ≤ 59/s.
- Always `stop_notify` before `disconnect`.

---

## 7. Synchronizing with BT-11 sEMG

Both devices have independent clocks and BLE notifications arrive in connection-event bursts (7.5–15 ms jitter). Never align using raw host receive timestamps alone:

1. Maintain one `ClockMap` per device:
   - **IMU:** `wrap_us = 2**32`, feed `(t0_us, host_ns)` per frame; sample `i` is at `unwrapped_t0 + i * 1000` µs.
   - **BT-11 sEMG:** `wrap_us = (2**32) * 1000`, feed `(timestamp_ms * 1000, host_ns)` per 10-sample frame (500 Hz, 2000 µs spacing).
2. In each 1-second bin, take the **minimum** `(host_ns - dev_us * 1000)` offset (delivery delay is non-negative) and fit a line through the bin minima to track both offset and crystal drift.
3. Map both streams onto the PC monotonic host timeline (`host_time_est_ns`) and verify with a **tap test** at session start (accel spike aligns with first sEMG burst; any remaining constant offset is a per-setup latency correction).
