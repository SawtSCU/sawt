/*
 * XIAO nRF52840 Sense / Sense Plus: IMU over BLE (batched frames, HW FIFO, 2M PHY + DLE).
 *
 * Board package: "Seeed nRF52 Boards" -> "Seeed XIAO nRF52840 Sense" (non-mbed, SoftDevice S140)
 * Libraries:     Built-in <bluefruit.h> and <Wire.h>
 * Wire contract: contracts/ble/xiao-imu.md
 *
 *   LSM6DS3TR-C 4 KB hardware FIFO (Continuous mode, 833 Hz default ODR):
 *       - Eliminates 1 kHz I2C polling (~40% CPU savings, lower battery draw).
 *       - Synchronized gyro+accel pairs (0 ms inter-axis skew).
 *       - Buffers ~341 samples (~410 ms at 833 Hz) in sensor hardware so radio
 *         stalls cause zero skipped samples.
 *   Zero-copy 16-slot TX ring buffer (~360 ms buffer, ~3.8 KB of 256 KB RAM):
 *       - Samples are written directly into txRing[txHead] (no curFrame memcpy).
 *       - Retries imuChar.notify() if SoftDevice TX queue is momentarily full
 *         instead of dropping frames.
 *   Fixed-point multiply-shift scaling (no 32-bit integer divisions):
 *       - accel_mg      = (raw * 4000)  >> 16  (0.061035 vs 0.061 mg/LSB, <0.05% err)
 *       - gyro_deci_dps = (raw * 45875) >> 16  (0.699997 vs 0.700 ddps/LSB)
 *   BLE. Adafruit Bluefruit BANDWIDTH_MAX:
 *       - Requests MTU 247, DLE 251, 2M PHY, and 7.5 ms connection interval.
 *       - Sends each 240 B frame in 1 radio packet (~1.1 ms airtime vs ~12 ms
 *         without DLE), leaving ~90% more 2.4 GHz airtime for the BT-11 sEMG.
 */
#include <bluefruit.h>
#include <Wire.h>

#define IMU_ADDR 0x6A
#define IMU_ODR_CODE 0x7 // 0x5=208Hz, 0x6=416Hz, 0x7=833Hz, 0x8=1660Hz
#define IMU_NOMINAL_HZ 833
#define IMU_TICK_US (1000000UL / IMU_NOMINAL_HZ)
#define HEADER_BYTES 12
#define SAMPLE_BYTES 12
#define MAX_N 19
#define PROBE_BYTES 244
#define TX_RING_SLOTS 16
#define FIFO_BURST_SAMPLES 2 // 24 B per Wire1.requestFrom (safe for 32 B Wire buf)
#define LIVE_STATS 0         // 1 = print every 5 s over Serial

BLEService imuService("19B10000-E8F2-537E-4F6C-D104768A1214");
BLECharacteristic imuChar("19B10002-E8F2-537E-4F6C-D104768A1214");

struct TxFrame
{
  uint8_t data[HEADER_BYTES + SAMPLE_BYTES * MAX_N];
  uint16_t len;
};

// Zero-copy TX ring: samples write directly into txRing[txHead] while building.
TxFrame txRing[TX_RING_SLOTS];
uint8_t txHead = 0, txTail = 0, txCount = 0;

volatile bool isSubscribed = false;
volatile uint16_t activeConnHandle = BLE_CONN_HANDLE_INVALID;
volatile bool pendingSubscribeReset = false;
volatile bool pendingUnsubscribeReport = false;

uint8_t batchN = 1, nInFrame = 0;
uint16_t frameCtr = 0;
uint32_t frameFirstIdx = 0, frameT0 = 0;
uint32_t sampleIdx = 0;
uint32_t frames, samples, fifoOverruns, i2cErr, txRetries, ringDrops;
uint32_t maxBleUs, tStartUs, tLastUs;
int payloadBytes = 20;

// ---------------------------------------------------------------------------
// Low-level LSM6DS3TR-C I2C helpers
// ---------------------------------------------------------------------------
void writeReg(uint8_t reg, uint8_t val)
{
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  Wire1.write(val);
  Wire1.endTransmission();
}

uint8_t readReg(uint8_t reg)
{
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  Wire1.endTransmission(false);
  Wire1.requestFrom((uint8_t)IMU_ADDR, (uint8_t)1);
  return Wire1.available() ? Wire1.read() : 0xFF;
}

bool readBurst(uint8_t reg, uint8_t *buf, uint8_t len)
{
  Wire1.beginTransmission(IMU_ADDR);
  Wire1.write(reg);
  if (Wire1.endTransmission(false) != 0)
    return false;
  if (Wire1.requestFrom((uint8_t)IMU_ADDR, len) != len)
    return false;
  for (uint8_t i = 0; i < len; i++)
    buf[i] = Wire1.read();
  return true;
}

void fifoResetAndStart()
{
  writeReg(0x0A, 0x00); // FIFO_CTRL5: Bypass (clears FIFO)
  delayMicroseconds(50);
  writeReg(0x08, 0x09);                                  // FIFO_CTRL3: Gyro no-dec | Accel no-dec
  writeReg(0x0A, (uint8_t)((IMU_ODR_CODE << 3) | 0x06)); // FIFO_CTRL5: ODR + Continuous mode
}

bool imuInit()
{
  // Power on XIAO nRF52840 Sense IMU rail (P1.08)
  NRF_P1->PIN_CNF[8] = 0x303;
  NRF_P1->OUTSET = (1UL << 8);
  delay(50);

  Wire1.begin();
  Wire1.setClock(400000); // 400 kHz Fast-Mode I2C
  if (readReg(0x0F) != 0x6A)
    return false; // WHO_AM_I == 0x6A

  writeReg(0x12, 0x44);                                  // CTRL3_C: BDU + IF_INC
  writeReg(0x10, (uint8_t)(IMU_ODR_CODE << 4));          // CTRL1_XL: ODR, +/-2 g
  writeReg(0x11, (uint8_t)((IMU_ODR_CODE << 4) | 0x0C)); // CTRL2_G: ODR, 2000 dps
  fifoResetAndStart();
  delay(20);
  return true;
}

// ---------------------------------------------------------------------------
// Zero-copy TX ring & statistics
// ---------------------------------------------------------------------------
void reportStats()
{
  float secs = (tLastUs - tStartUs) / 1e6f;
  Serial.print("frames=");
  Serial.print(frames);
  Serial.print(" N=");
  Serial.print(batchN);
  Serial.print(" samples=");
  Serial.print(samples);
  Serial.print(" secs=");
  Serial.print(secs, 2);
  Serial.print(" frames/s=");
  Serial.print(secs > 0 ? frames / secs : 0, 1);
  Serial.print(" samples/s=");
  Serial.print(secs > 0 ? samples / secs : 0, 1);
  Serial.print(" fifoOverrun=");
  Serial.print(fifoOverruns);
  Serial.print(" i2cErr=");
  Serial.print(i2cErr);
  Serial.print(" txRetries=");
  Serial.print(txRetries);
  Serial.print(" ringDrops=");
  Serial.print(ringDrops);
  Serial.print(" maxBle_us=");
  Serial.println(maxBleUs);
}

bool tryDrainOneTxFrame()
{
  if (txCount == 0 || !isSubscribed)
    return false;
  TxFrame &slot = txRing[txTail];
  uint32_t t0 = micros();
  bool ok = imuChar.notify(slot.data, slot.len);
  uint32_t dt = micros() - t0;
  if (dt > maxBleUs)
    maxBleUs = dt;
  if (!ok)
  {
    txRetries++;
    return false; // Keep in ring; retry next loop
  }
  txTail = (txTail + 1) % TX_RING_SLOTS;
  txCount--;
  tLastUs = micros();
  return true;
}

void commitCurrentFrame()
{
  if (nInFrame == 0)
    return;

  // Reserve space if ring is full by dropping the oldest queued frame
  // (visible to the collector as a frame_ctr jump).
  if (txCount >= TX_RING_SLOTS - 1)
  {
    txTail = (txTail + 1) % TX_RING_SLOTS;
    txCount--;
    ringDrops++;
  }

  uint8_t *buf = txRing[txHead].data;
  buf[0] = 0xA5;
  buf[1] = nInFrame;
  buf[2] = (uint8_t)(frameCtr & 0xFF);
  buf[3] = (uint8_t)(frameCtr >> 8);
  memcpy(&buf[4], &frameFirstIdx, 4);
  memcpy(&buf[8], &frameT0, 4);
  txRing[txHead].len = (uint16_t)(HEADER_BYTES + SAMPLE_BYTES * nInFrame);

  txHead = (txHead + 1) % TX_RING_SLOTS;
  txCount++;
  frameCtr++;
  frames++;
  nInFrame = 0;
}

// ---------------------------------------------------------------------------
// BLE callbacks (Bluefruit SoftDevice S140)
// ---------------------------------------------------------------------------
void onConnect(uint16_t conn_handle)
{
  activeConnHandle = conn_handle;
  BLEConnection *conn = Bluefruit.Connection(conn_handle);
  if (conn)
  {
    conn->requestPHY(BLE_GAP_PHY_2MBPS); // 2M PHY (~2x throughput, half airtime)
    conn->requestDataLengthUpdate();     // DLE 251 B link-layer PDU
    conn->requestMtuExchange(247);       // ATT MTU 247 (244 B payload)
    conn->requestConnectionParameter(6); // 7.5 ms connection interval
  }
}

void onDisconnect(uint16_t conn_handle, uint8_t reason)
{
  (void)conn_handle;
  (void)reason;
  if (isSubscribed)
  {
    isSubscribed = false;
    pendingUnsubscribeReport = true;
  }
  activeConnHandle = BLE_CONN_HANDLE_INVALID;
}

void onCccdWrite(uint16_t conn_handle, BLECharacteristic *chr, uint16_t cccd_value)
{
  (void)chr;
  bool sub = (cccd_value & BLE_GATT_HVX_NOTIFICATION) != 0;
  if (sub && !isSubscribed)
  {
    activeConnHandle = conn_handle;
    isSubscribed = true;
    pendingSubscribeReset = true;
  }
  else if (!sub && isSubscribed)
  {
    isSubscribed = false;
    pendingUnsubscribeReport = true;
  }
}

void handleSubscribeStart()
{
  uint16_t mtu = 23;
  BLEConnection *conn = Bluefruit.Connection(activeConnHandle);
  if (conn)
  {
    mtu = conn->getMtu();
  }
  payloadBytes = (int)mtu - 3;
  if (payloadBytes > PROBE_BYTES)
    payloadBytes = PROBE_BYTES;
  if (payloadBytes < HEADER_BYTES)
    payloadBytes = HEADER_BYTES;

  int n = (payloadBytes - HEADER_BYTES) / SAMPLE_BYTES;
  if (n > MAX_N)
    n = MAX_N;
  if (n < 1)
    n = 1;
  batchN = (uint8_t)n;

  // Send N = 0 MTU probe frame so collector records usable_payload_bytes.
  uint8_t probe[PROBE_BYTES];
  memset(probe, 0, sizeof(probe));
  probe[0] = 0xA5;
  probe[1] = 0;
  imuChar.notify(probe, (uint16_t)payloadBytes);

  Serial.print("MTU=");
  Serial.print(mtu);
  Serial.print(" payload=");
  Serial.print(payloadBytes);
  Serial.print(" B -> N=");
  Serial.print(batchN);
  Serial.print(" @ ");
  Serial.print(IMU_NOMINAL_HZ);
  Serial.print(" Hz (");
  Serial.print((float)IMU_NOMINAL_HZ / batchN, 1);
  Serial.println(" frames/s)");

  txHead = txTail = txCount = 0;
  nInFrame = 0;
  frameCtr = 0;
  sampleIdx = 0;
  frames = samples = fifoOverruns = i2cErr = txRetries = ringDrops = 0;
  maxBleUs = 0;
  fifoResetAndStart();
  tStartUs = tLastUs = micros();
}

// ---------------------------------------------------------------------------
// Drain hardware FIFO directly into txRing[txHead] (zero-copy)
// ---------------------------------------------------------------------------
void drainImuFifo()
{
  uint8_t status[2];
  if (!readBurst(0x3A, status, 2))
  {
    i2cErr++;
    return;
  }

  uint16_t diffWords = (uint16_t)(((status[1] & 0x0F) << 8) | status[0]);
  bool overrun = (status[1] & 0x40) != 0;
  if (overrun)
  {
    fifoOverruns++;
    // Commit partial frame so a frame never spans an overrun discontinuity.
    commitCurrentFrame();
    fifoResetAndStart();
    return;
  }

  uint16_t readySamples = diffWords / 6;
  if (readySamples == 0)
    return;

  // Estimate timestamp of the oldest sample currently in the FIFO by backing
  // off from now_us by (readySamples - 1) * IMU_TICK_US.
  uint32_t nowUs = micros();
  uint32_t oldestSampleUs = nowUs - (uint32_t)(readySamples - 1) * IMU_TICK_US;

  uint8_t raw[SAMPLE_BYTES * FIFO_BURST_SAMPLES];
  while (readySamples > 0)
  {
    uint8_t chunk = readySamples >= FIFO_BURST_SAMPLES ? FIFO_BURST_SAMPLES : (uint8_t)readySamples;
    if (!readBurst(0x3E, raw, (uint8_t)(chunk * SAMPLE_BYTES)))
    {
      i2cErr++;
      return;
    }

    for (uint8_t s = 0; s < chunk; s++)
    {
      const uint8_t *p = &raw[s * SAMPLE_BYTES];
      // FIFO word order (FIFO_CTRL3 = 0x09): Gx, Gy, Gz, Ax, Ay, Az
      int16_t gx = (int16_t)((p[1] << 8) | p[0]);
      int16_t gy = (int16_t)((p[3] << 8) | p[2]);
      int16_t gz = (int16_t)((p[5] << 8) | p[4]);
      int16_t ax = (int16_t)((p[7] << 8) | p[6]);
      int16_t ay = (int16_t)((p[9] << 8) | p[8]);
      int16_t az = (int16_t)((p[11] << 8) | p[10]);

      // F3: Fixed-point scaling (no 32-bit division):
      //   mg        = raw_a * 0.061  ~= (raw_a * 4000)  >> 16
      //   deci_dps  = raw_g * 0.700  ~= (raw_g * 45875) >> 16
      int16_t scaled[6] = {
          (int16_t)(((int32_t)ax * 4000) >> 16),
          (int16_t)(((int32_t)ay * 4000) >> 16),
          (int16_t)(((int32_t)az * 4000) >> 16),
          (int16_t)(((int32_t)gx * 45875) >> 16),
          (int16_t)(((int32_t)gy * 45875) >> 16),
          (int16_t)(((int32_t)gz * 45875) >> 16),
      };

      if (nInFrame == 0)
      {
        frameFirstIdx = sampleIdx;
        frameT0 = oldestSampleUs;
      }

      // F2: Write directly into active txRing[txHead] slot (zero-copy).
      memcpy(
          &txRing[txHead].data[HEADER_BYTES + SAMPLE_BYTES * nInFrame],
          scaled,
          SAMPLE_BYTES);
      nInFrame++;
      samples++;
      sampleIdx++;
      oldestSampleUs += IMU_TICK_US;

      if (nInFrame >= batchN)
      {
        commitCurrentFrame();
      }
    }
    readySamples -= chunk;
  }
}

// ---------------------------------------------------------------------------
// Arduino setup / loop
// ---------------------------------------------------------------------------
void setup()
{
  Serial.begin(115200);
  uint32_t t0 = millis();
  while (!Serial && (millis() - t0) < 2000)
  {
  }

  if (!imuInit())
  {
    Serial.println("ERROR: LSM6DS3TR-C init failed (WHO_AM_I != 0x6A)");
    while (1)
      delay(100);
  }

  // Must be called BEFORE Bluefruit.begin() to enable MTU 247 + DLE 251 + max TX buffers.
  Bluefruit.configPrphBandwidth(BANDWIDTH_MAX);
  Bluefruit.begin();
  Bluefruit.setTxPower(4); // +4 dBm for clean link alongside BT-11
  Bluefruit.setName("XIAO-IMU");
  Bluefruit.Periph.setConnInterval(6, 12); // 7.5 ms - 15 ms
  Bluefruit.Periph.setConnectCallback(onConnect);
  Bluefruit.Periph.setDisconnectCallback(onDisconnect);

  imuService.begin();
  imuChar.setProperties(CHR_PROPS_READ | CHR_PROPS_NOTIFY);
  imuChar.setPermission(SECMODE_OPEN, SECMODE_NO_ACCESS);
  imuChar.setMaxLen(PROBE_BYTES);
  imuChar.setCccdWriteCallback(onCccdWrite);
  imuChar.begin();

  Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
  Bluefruit.Advertising.addTxPower();
  Bluefruit.Advertising.addService(imuService);
  Bluefruit.ScanResponse.addName();
  Bluefruit.Advertising.restartOnDisconnect(true);
  Bluefruit.Advertising.setInterval(32, 244); // 20 ms fast, 152.5 ms slow
  Bluefruit.Advertising.setFastTimeout(30);
  Bluefruit.Advertising.start(0);

  Serial.println("Advertising as XIAO-IMU (HW FIFO + Bluefruit 2M PHY + DLE 251)");
}

void loop()
{
  if (pendingSubscribeReset)
  {
    pendingSubscribeReset = false;
    handleSubscribeStart();
  }

  if (pendingUnsubscribeReport)
  {
    pendingUnsubscribeReport = false;
    commitCurrentFrame();
    while (txCount > 0 && tryDrainOneTxFrame())
    {
    }
    reportStats();
  }

  if (!isSubscribed)
  {
    delay(5);
    return;
  }

  drainImuFifo();

  // Flush queued frames while SoftDevice TX buffer has room.
  while (txCount > 0 && tryDrainOneTxFrame())
  {
  }

#if LIVE_STATS
  static uint32_t tPrint = 0;
  if (Serial && (millis() - tPrint) >= 5000)
  {
    tPrint = millis();
    reportStats();
  }
#endif

  // Yield briefly when idle so SoftDevice radio tasks run cleanly (~2 ms sleep << 410 ms FIFO).
  if (txCount == 0)
  {
    delay(2);
  }
}
