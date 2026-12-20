/*
 * XIAO nRF52840 Sense Plus: IMU over BLE, 1000 Hz, batched frames.
 * Board package: Seeed nRF52 mbed-enabled. Library: ArduinoBLE.
 * Authoritative wire contract: contracts/ble/xiao-imu.md
 *
 * Optimizations over the baseline sketch (100% wire-compatible):
 *   1. 4-frame TX ring buffer: completed frames are queued and flushed via
 *      imuChar.writeValue() only when >= 400 us of headroom remains before the
 *      next 1 ms I2C tick (or when the ring is nearly full), cutting maxLateUs
 *      and radio-induced tick skips.
 *   2. Explicit TX failure tracking (txErr) and max BLE write duration
 *      (maxBleUs) printed in reportStats() on unsubscribe/disconnect.
 *   3. Exact same 19B10002 characteristic, 12-byte <BBHII header, N=0 MTU
 *      probe on subscribe, and <6h sample scaling.
 */
#include <ArduinoBLE.h>
#include <Wire.h>

#define IMU_ADDR            0x6A
#define SAMPLE_RATE_HZ      1000
#define TICK_US             (1000000UL / SAMPLE_RATE_HZ)
#define ODR_CODE            0x8        // sensor ODR 1660 Hz (0x7 = 833 Hz)
#define HEADER_BYTES        12
#define SAMPLE_BYTES        12
#define MAX_N               19
#define PROBE_BYTES         244
#define TX_RING_SLOTS       4
#define TX_HEADROOM_US      400        // only flush BLE when >= 400 us before next tick
#define LIVE_STATS          0          // 1 = print every 5 s (can cost a late tick)

BLEService imuService("19B10000-E8F2-537E-4F6C-D104768A1214");
BLECharacteristic imuChar("19B10002-E8F2-537E-4F6C-D104768A1214",
                          BLERead | BLENotify, PROBE_BYTES);

struct TxFrame {
  uint8_t  data[HEADER_BYTES + SAMPLE_BYTES * MAX_N];
  uint16_t len;
};

// Active frame being filled + small TX ring to decouple I2C ticks from BLE writes.
uint8_t  curFrame[HEADER_BYTES + SAMPLE_BYTES * MAX_N];
TxFrame  txRing[TX_RING_SLOTS];
uint8_t  txHead = 0, txTail = 0, txCount = 0;

uint8_t  batchN = 1, nInFrame = 0;
uint16_t frameCtr = 0;
uint32_t frameFirstIdx = 0, frameT0 = 0;
uint32_t tickIdx = 0, nextTickUs = 0;
uint32_t frames, samples, skipped, i2cErr, txErr, ringDrops;
uint32_t maxLateUs, maxBleUs, tStartUs, tLastUs;
int      payloadBytes = 0;

void writeReg(uint8_t reg, uint8_t val) {
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  Wire1.write(val);
  Wire1.endTransmission();
}

uint8_t readReg(uint8_t reg) {
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  Wire1.endTransmission(false);
  Wire1.requestFrom((uint8_t)IMU_ADDR, (uint8_t)1);
  return Wire1.available() ? Wire1.read() : 0xFF;
}

bool readBurst(uint8_t reg, uint8_t *buf, uint8_t len) {
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  if (Wire1.endTransmission(false) != 0) return false;
  if (Wire1.requestFrom((uint8_t)IMU_ADDR, len) != len) return false;
  for (uint8_t i = 0; i < len; i++) buf[i] = Wire1.read();
  return true;
}

bool imuInit() {
  NRF_P1->PIN_CNF[8] = 0x303;               // IMU power, high drive
  NRF_P1->OUTSET = (1UL << 8);
  delay(50);
  Wire1.begin();
  Wire1.setClock(400000);                   // 400 kHz I2C
  if (readReg(0x0F) != 0x6A) return false;
  writeReg(0x12, 0x44);                     // BDU + auto-increment
  writeReg(0x10, (ODR_CODE << 4));          // accel: ODR, +/-2 g
  writeReg(0x11, (ODR_CODE << 4) | 0x0C);   // gyro : ODR, 2000 dps
  delay(50);
  return true;
}

void reportStats() {
  float secs = (tLastUs - tStartUs) / 1e6f;
  Serial.print("frames=");      Serial.print(frames);
  Serial.print(" N=");          Serial.print(batchN);
  Serial.print(" samples=");    Serial.print(samples);
  Serial.print(" secs=");       Serial.print(secs, 2);
  Serial.print(" frames/s=");   Serial.print(secs > 0 ? frames / secs : 0, 1);
  Serial.print(" samples/s=");  Serial.print(secs > 0 ? samples / secs : 0, 1);
  Serial.print(" skipped=");    Serial.print(skipped);
  Serial.print(" i2cErr=");     Serial.print(i2cErr);
  Serial.print(" txErr=");      Serial.print(txErr);
  Serial.print(" ringDrops=");  Serial.print(ringDrops);
  Serial.print(" maxLate_us="); Serial.print(maxLateUs);
  Serial.print(" maxBle_us=");  Serial.println(maxBleUs);
}

void drainOneTxFrame() {
  if (txCount == 0) return;
  TxFrame &slot = txRing[txTail];
  uint32_t t0 = micros();
  int written = imuChar.writeValue(slot.data, slot.len);
  uint32_t dt = micros() - t0;
  if (dt > maxBleUs) maxBleUs = dt;
  if (written != slot.len) {
    txErr++;
  }
  txTail = (txTail + 1) % TX_RING_SLOTS;
  txCount--;
  tLastUs = micros();
}

void drainAllTxFrames() {
  while (txCount > 0) {
    drainOneTxFrame();
  }
}

void enqueueCurrentFrame() {
  if (nInFrame == 0) return;
  curFrame[0] = 0xA5;
  curFrame[1] = nInFrame;
  curFrame[2] = frameCtr & 0xFF;
  curFrame[3] = frameCtr >> 8;
  memcpy(&curFrame[4], &frameFirstIdx, 4);
  memcpy(&curFrame[8], &frameT0, 4);
  uint16_t len = HEADER_BYTES + SAMPLE_BYTES * nInFrame;

  if (txCount == TX_RING_SLOTS) {
    // Ring full: drop oldest queued frame (visible to collector as frame_ctr jump).
    txTail = (txTail + 1) % TX_RING_SLOTS;
    txCount--;
    ringDrops++;
  }
  memcpy(txRing[txHead].data, curFrame, len);
  txRing[txHead].len = len;
  txHead = (txHead + 1) % TX_RING_SLOTS;
  txCount++;

  frameCtr++;
  frames++;
  nInFrame = 0;
}

void skipTicks(uint32_t k) {                 // a frame never spans a gap in the index
  enqueueCurrentFrame();
  tickIdx += k;
  nextTickUs += k * TICK_US;
  skipped += k;
}

void onSubscribed() {
  // ArduinoBLE cuts a notification to (MTU - 3) and returns the bytes sent,
  // so a long probe tells us the usable payload. N = 0 marks it as a probe.
  uint8_t probe[PROBE_BYTES];
  memset(probe, 0, sizeof(probe));
  probe[0] = 0xA5;
  probe[1] = 0;
  payloadBytes = imuChar.writeValue(probe, PROBE_BYTES);
  int n = (payloadBytes - HEADER_BYTES) / SAMPLE_BYTES;
  if (n > MAX_N) n = MAX_N;
  if (n < 1) n = 1;
  batchN = (uint8_t)n;

  Serial.print("usable payload = "); Serial.print(payloadBytes);
  Serial.print(" bytes -> N = ");    Serial.print(batchN);
  Serial.print(" samples/frame -> "); Serial.print(1000.0f / batchN, 1);
  Serial.println(" frames/s");
  if (batchN < 14) {
    Serial.println("WARNING: payload too small for 1000 Hz, frames will exceed what the link carries");
  }

  txHead = txTail = txCount = 0;
  nInFrame = 0;
  frameCtr = 0;
  frames = samples = skipped = i2cErr = txErr = ringDrops = 0;
  maxLateUs = maxBleUs = 0;
  tickIdx = 0;
  nextTickUs = micros() + 5000;              // first tick 5 ms from now
  tStartUs = tLastUs = micros();
}

void setup() {
  Serial.begin(115200);
  while (!Serial && millis() < 3000);
  if (!imuInit()) { Serial.println("IMU init failed"); while (1); }
  if (!BLE.begin()) { Serial.println("BLE init failed"); while (1); }

  BLE.setConnectionInterval(0x0006, 0x0006); // request 7.5 ms (the central decides)
  BLE.setLocalName("XIAO-IMU");
  BLE.setAdvertisedService(imuService);
  imuService.addCharacteristic(imuChar);
  BLE.addService(imuService);
  BLE.advertise();
  Serial.println("Advertising as XIAO-IMU (1 kHz batched frames)");
}

void loop() {
  BLEDevice central = BLE.central();
  if (!central) return;

  bool wasSub = false;
#if LIVE_STATS
  uint32_t tPrint = millis();
#endif

  while (central.connected()) {
    bool sub = imuChar.subscribed();
    if (sub != wasSub) {
      if (sub) {
        onSubscribed();
      } else {
        enqueueCurrentFrame();
        drainAllTxFrames();
        reportStats();
      }
      wasSub = sub;
    }
    if (!sub) continue;

    uint32_t now = micros();
    int32_t late = (int32_t)(now - nextTickUs);

    // Not time for the next sample yet: use inter-tick headroom to push queued BLE frames.
    if (late < 0) {
      if (txCount > 0 && (-late >= (int32_t)TX_HEADROOM_US || txCount >= TX_RING_SLOTS - 1)) {
        drainOneTxFrame();
      }
      continue;
    }

    if (late >= (int32_t)TICK_US) {          // we were blocked: skip whole ticks
      skipTicks((uint32_t)late / TICK_US);
      late = (int32_t)(now - nextTickUs);
    }
    if ((uint32_t)late > maxLateUs) maxLateUs = (uint32_t)late;

    uint8_t raw[12];
    if (!readBurst(0x22, raw, 12)) {
      i2cErr++;
      skipTicks(1);
      continue;
    }

    int16_t g[3], a[3];
    for (int i = 0; i < 3; i++) {
      g[i] = (int16_t)((raw[2 * i + 1] << 8) | raw[2 * i]);
      a[i] = (int16_t)((raw[6 + 2 * i + 1] << 8) | raw[6 + 2 * i]);
    }
    int16_t d[6] = {
      (int16_t)((int32_t)a[0] * 61 / 1000), (int16_t)((int32_t)a[1] * 61 / 1000),
      (int16_t)((int32_t)a[2] * 61 / 1000), (int16_t)((int32_t)g[0] * 7 / 10),
      (int16_t)((int32_t)g[1] * 7 / 10),    (int16_t)((int32_t)g[2] * 7 / 10)
    };

    if (nInFrame == 0) {
      frameFirstIdx = tickIdx;
      frameT0 = nextTickUs;
    }
    memcpy(&curFrame[HEADER_BYTES + SAMPLE_BYTES * nInFrame], d, SAMPLE_BYTES);
    nInFrame++;
    samples++;
    tickIdx++;
    nextTickUs += TICK_US;

    if (nInFrame >= batchN) {
      enqueueCurrentFrame();
    }

#if LIVE_STATS
    if (Serial && millis() - tPrint >= 5000) {
      tPrint = millis();
      reportStats();
    }
#endif
  }

  if (wasSub) {
    enqueueCurrentFrame();
    drainAllTxFrames();
    reportStats();
  }
}
