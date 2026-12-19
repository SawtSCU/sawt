# Backend V3: Design, Endpoints, Wire Protocol, and Schema (Phase 3)

This document is the unified structural reference for Phase 3 (`com.sawt.translation` thin WebSocket gateway + `apps/model-worker` real-time streaming inference): endpoints, the `stream-v1` Binary WebSocket protocol, latency budget, limits/timeouts, anonymized `stream_session_metrics` schema, and package layouts.

- **Techniques, decisions, and workflows:** [decisions-and-flows.md](decisions-and-flows.md)
- **Implementation & verification tracking:** [checklist.md](checklist.md)
- **Worker implementation plan:** [../../../apps/model-worker/docs/implementation-plan.md](../../../apps/model-worker/docs/implementation-plan.md)
- **Earlier phases:** [v1/design.md](../v1/design.md) · [v2/design.md](../v2/design.md)

> **Status:** Replaces the earlier `esl-prep-v1` HTTP+SSE single-window prototype for live signing. Target end-to-end perceived latency is **< 200 ms** for continuous word-by-word Egyptian Sign Language (ESL) → Arabic translation with mobile-first TTS (and optional async server TTS).

## Contents

- [1. Endpoints](#1-endpoints)
- [2. System Architecture & Responsibility Split](#2-system-architecture--responsibility-split)
- [3. Hardware Sensor Context](#3-hardware-sensor-context)
- [4. Binary WebSocket Protocol (`stream-v1`)](#4-binary-websocket-protocol-stream-v1)
- [5. Latency Budget (< 200 ms Target)](#5-latency-budget--200-ms-target)
- [6. Limits, Guards, and Timeouts](#6-limits-guards-and-timeouts)
- [7. Phase-Delta Schema: `stream_session_metrics`](#7-phase-delta-schema-stream_session_metrics)
- [8. Package Layouts](#8-package-layouts)

---

## 1. Endpoints

| Protocol / Method | Path | Owner | Auth | Purpose |
| :--- | :--- | :--- | :--- | :--- |
| `WSS` | `/api/v1/translations/stream` | `com.sawt.translation` (API gateway, public) | `Authorization: Bearer <JWT>` on upgrade | Zero-parse binary/text WebSocket proxy to the model worker |
| `WS` | `/internal/v1/translate` | `apps/model-worker` (internal network only) | None (not published outside Compose / cluster) | Continuous `stream-v1` word-by-word translation & optional async TTS |
| `GET` | `/healthz` | `apps/model-worker` | None | Returns `{"status":"ok","modelVersion":"…","ttsEngine":"…"}` |

> Interactive documentation (`/docs`, `/redoc`, `/openapi.json`) is intentionally disabled on `apps/model-worker`.

The API gateway forwards binary and text WebSocket frames **unchanged** and attaches only an `X-Request-Id` header on the internal upgrade so worker logs can be correlated with gateway logs without exposing any user ID.

---

## 2. System Architecture & Responsibility Split

```mermaid
flowchart LR
    subgraph Hardware["Wearable Sensors (BLE)"]
        BT11["BT-11 Armband\n8-ch sEMG @ 500 Hz\n+ 9-ch IMU @ 50 Hz"]
        XIAO["XIAO-IMU\n6-ch IMU"]
    end

    subgraph Mobile["Android App"]
        BLE["BLE Reassembly &\nClock Alignment (~100 ms buffer)"]
        Prep["Signal Preprocessing\n(Filter + Normalize)"]
        WSClient["Binary WebSocket Client\n(~0.9–1.1 KB float16 / 50–100 ms)"]
        LocalTTS["On-Device Arabic TTS\n(Default)"]
    end

    subgraph Gateway["Thin API Gateway (apps/api)"]
        Auth["JWT Auth + Rate/Session Limits\n(Handshake only)"]
        Proxy["Zero-Parse Binary/Text\nWebSocket Pass-Through"]
    end

    subgraph Worker["Model Worker (apps/model-worker)"]
        Session["Per-Session Ring Buffer\n& Model State"]
        Backpressure["Latest-Window-Only Scheduler\n(Drop Stale, Never Queue)"]
        Runtime["StreamingWordModel Interface\n(Local / ONNX / Triton GPU)"]
        Stabilizer["Word Stability & Cooldown Filter\n(partial / final)"]
        ServerTTS["Optional Async Server TTS\n(only if tts=true)"]
    end

    BT11 --> BLE
    XIAO --> BLE
    BLE --> Prep --> WSClient
    WSClient <-->|"Persistent WSS\n(Binary up / JSON down)"| Auth
    Auth --> Proxy
    Proxy <-->|"Internal WS /internal/v1/translate"| Session
    Session --> Backpressure --> Runtime --> Stabilizer
    Stabilizer -->|"partial / final JSON"| Proxy
    Stabilizer -.->|"if tts=true"| ServerTTS -.->|"Binary PCM chunks"| Proxy
    WSClient -->|"final word"| LocalTTS
```

| Layer | Owns | Explicitly Does NOT Own |
| :--- | :--- | :--- |
| **Android Mobile** | Dual-BLE reassembly (BT-11 + XIAO), monotonic clock alignment, signal filtering/normalization, emitting aligned 50–100 ms `float16` delta chunks, local Arabic TTS playback, offline fallback. | Long-horizon multi-second re-uploads; server-side model state. |
| **Thin Gateway (`apps/api`)** | JWT verification on WebSocket connect, per-user concurrency caps, max frame size/rate limits, `X-Request-Id` correlation, raw binary/text frame forwarding, anonymized session metrics persistence. | Signal decoding, Base64/JSON signal parsing, model orchestration. |
| **Model Worker (`apps/model-worker`)** | Binary frame decoding (`np.frombuffer`), per-session rolling ring buffer / hidden state, inference scheduling with latest-window-only backpressure, word stabilization (`partial` / `final`), optional async TTS, strict no-PII/no-signal logging. | BLE packet reassembly, signal filtering/normalization, user identity/JWTs. |

---

## 3. Hardware Sensor Context

Per the BT-11 manufacturer protocol documented in `tools/ble-collector/src/sawt_ble_collector/protocol.py`:

| Device | Frame Size | Rate | Layout |
| :--- | :--- | :--- | :--- |
| **BT-11 Armband** | 98 bytes | 50 Hz frames (10 sEMG samples/frame = 500 Hz) | `[0:2]` `AA AA` header, `[2]` length (`0x5F`), `[3:7]` big-endian `timestamp_ms`, `[7:10]` accel XYZ (`uint8`), `[10:13]` gyro XYZ (`uint8`), `[13:16]` pitch/roll/yaw (`uint8`), `[16:96]` `EMG1–EMG10` (**10 time samples × 8 channels** `uint8`), `[96]` battery, `[97]` `0x55` footer. |
| **XIAO-IMU** | 12 bytes (`<6h`) | ~10–50 Hz | `accel_x/y/z` (`int16` mg), `gyro_x/y/z` (`int16` 0.1 deg/s). No device timestamp; timestamped on phone receive. |

Because the two sensors run on independent clocks with BLE jitter, the phone aligns both streams onto a single monotonic clock before uploading compact delta chunks. **Channel counts, sample rates, and numeric types are declared in the session handshake** rather than hardcoded into the frame format.

---

## 4. Binary WebSocket Protocol (`stream-v1`)

### 4.1 Session Handshake (Text JSON)

First message sent by the client immediately after WebSocket connect:

```json
{
  "type": "start",
  "protocol": "stream-v1",
  "semg": { "hz": 500, "channels": 8, "dtype": "f16" },
  "imu":  { "hz": 50,  "channels": 6, "dtype": "f16" },
  "tts": false
}
```

- `semg.channels` and `imu.channels` are validated against the active model's `accepts(spec)` check (for the current `esl-logreg-115a4de5` bundle trained on all streams: `semg = 8 ch @ 500 Hz`, `imu = 15 ch @ 50 Hz` [6 XIAO + 9 armband]).
- `tts` defaults to `false` (mobile uses on-device TTS). Set `true` to enable optional asynchronous server-side PCM audio streaming.
- Unknown fields or wrong types are rejected (`extra="forbid"`, `strict=True`).

Worker success response:

```json
{
  "type": "ready",
  "sessionId": "sess-9f3a1c2b4d0e",
  "modelVersion": "esl-logreg-115a4de5",
  "chunkTargetMs": 100,
  "ttsAudio": null
}
```

When `tts` is `true`, `ttsAudio` is `{"encoding": "pcm_s16le", "sampleRateHz": 16000, "channels": 1}`.

### 4.2 Client → Server: Sensor Delta Frame (Binary)

Sent every 50–100 ms while signing. Little-endian (`<IIHH`), zero Base64, zero JSON:

```text
Offset  Size  Type     Field
──────  ────  ───────  ──────────────────────────────────────────────
0       4     uint32   seq          Monotonic chunk sequence number
4       4     uint32   t_ms         Client monotonic ms since start
8       2     uint16   semg_n       Number of sEMG rows in this chunk
10      2     uint16   imu_n        Number of IMU rows in this chunk
12      S     float16  semg_data    Row-major [semg_n][semg.channels]
12+S    I     float16  imu_data     Row-major [imu_n][imu.channels]
```

Where `S = semg_n * semg.channels * 2` and `I = imu_n * imu.channels * 2`.
- 100 ms chunk (`8-ch sEMG @ 500 Hz`, `6-ch IMU @ 50 Hz`): `12 + 800 + 60 = 872 bytes` (~8.7 KB/s).
- 100 ms chunk (`8-ch sEMG @ 500 Hz`, `15-ch IMU @ 50 Hz`): `12 + 800 + 150 = 962 bytes` (~9.6 KB/s).

**Validation rules (worker, on every frame):**
- Length ≤ `32,768` bytes (`MAX_BINARY_FRAME_BYTES`).
- Exact byte length equals `12 + S + I`.
- All decoded values are finite (no `NaN` or `Inf`).
- Sequence gaps (`chunk.seq > last_seq + 1`) are counted in `dropped_chunks`.
- Error messages never echo raw signal data.

### 4.3 Server → Client: Control & Word Events (Text JSON)

```json
{"type": "partial", "wordId": 4, "word": "أهلاً", "gloss": "WAVE", "confidence": 0.78, "seq": 42}
{"type": "final",   "wordId": 4, "word": "أهلاً", "gloss": "WAVE", "confidence": 0.94, "seq": 44}
{"type": "ended",   "wordsFinalized": 4}
{"type": "error",   "code": "INVALID_FRAME", "message": "...", "requestId": "..."}
```

| Event `type` | Semantics |
| :--- | :--- |
| `partial` | Live, revisable word hypothesis for instant on-screen captioning (< 150 ms). |
| `final` | Committed Arabic word after `WordStabilizer` confirms stability. Triggers on-device TTS immediately. |
| `tts_done` | Emitted when all optional server TTS PCM chunks for `wordId` have been sent (`{wordId, chunkCount}`). |
| `ended` | Acknowledgement emitted before closing cleanly after client sends `{"type": "end"}`. |
| `error` | Error codes: `INVALID_FRAME`, `UNSUPPORTED_STREAM_SPEC`, `INFERENCE_FAILED`, `TTS_FAILED`, `SESSION_TIMEOUT`. |

### 4.4 Server → Client: Optional TTS Audio (Binary, only if `tts: true`)

```text
Offset  Size  Type     Field
──────  ────  ───────  ──────────────────────────────────────
0       4     uint32   wordId       Matches the `final` event
4       4     uint32   chunkSeq     0, 1, 2, ... per word
8       N     bytes    pcm_s16le    ~100 ms (3,200 bytes @ 16 kHz mono)
```

Sent in a background `asyncio.Task` so synthesis never delays the inference loop.

---

## 5. Latency Budget (< 200 ms Target)

| Stage | Target Budget | Mechanism |
| :--- | :---: | :--- |
| Mobile BLE collection + alignment + preprocessing | **50–100 ms** | Fixed 50–100 ms micro-chunks; no waiting for end-of-sign silence. |
| Mobile → Gateway → Worker uplink | **20–45 ms** | Persistent WebSocket; raw `float16` binary (~0.9–1.0 KB/chunk, no Base64/JSON). |
| Gateway pass-through | **< 3 ms** | Co-located private network; zero sensor deserialization in Java. |
| Worker inference + stability check | **3–25 ms** | Pre-allocated NumPy `float32` ring buffer; measured **3.7 ms** mean with `esl-logreg-115a4de5`. |
| Worker → Gateway → Mobile downlink | **20–45 ms** | Tiny ~80-byte JSON frame; mobile speaks immediately via on-device TTS. |
| **End-to-end (chunk → word on phone)** | **~95–190 ms** | **Under 200 ms** |

---

## 6. Limits, Guards, and Timeouts

| Guard | Default | Behavior |
| :--- | :--- | :--- |
| Handshake timeout | `10 s` | Worker sends `SESSION_TIMEOUT` error and closes with `1008`. |
| Idle frame timeout | `30 s` | Worker sends `SESSION_TIMEOUT` error and closes with `1000`. |
| Max binary frame size | `32 KB` | Worker rejects frame with `INVALID_FRAME`; gateway closes oversized frames with `1009`. |
| Max concurrent streams per user | `1` (gateway) | Enforced at `apps/api` before opening internal worker socket. |
| Max session duration (gateway) | `15 min` | Client transparently reconnects to recycle buffers/sockets. |
| Backpressure policy | Latest-window-only | Single `asyncio.Event` wakes inference; stale windows are never queued. |

---

## 7. Phase-Delta Schema: `stream_session_metrics`

One row recorded per closed session by the API gateway (takes the next free Flyway migration number on merge, e.g. `V19`). Contains **no** user ID, device ID, IP address, sensor signals, translated words, or audio bytes.

```sql
CREATE TABLE stream_session_metrics (
    id                 BIGSERIAL    PRIMARY KEY,
    model_version      VARCHAR(64)  NOT NULL,
    tts_enabled        BOOLEAN      NOT NULL DEFAULT FALSE,
    close_reason       VARCHAR(32)  NOT NULL,
    duration_ms        INTEGER      NOT NULL CHECK (duration_ms >= 0),
    chunks_received    INTEGER      NOT NULL DEFAULT 0 CHECK (chunks_received >= 0),
    chunks_dropped     INTEGER      NOT NULL DEFAULT 0 CHECK (chunks_dropped >= 0),
    words_finalized    INTEGER      NOT NULL DEFAULT 0 CHECK (words_finalized >= 0),
    p50_inference_ms   INTEGER      CHECK (p50_inference_ms >= 0),
    p95_inference_ms   INTEGER      CHECK (p95_inference_ms >= 0),
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    CONSTRAINT ck_stream_metrics_close_reason CHECK (close_reason IN
        ('client_close', 'client_disconnect', 'idle_timeout', 'max_duration', 'worker_error'))
);
CREATE INDEX idx_stream_session_metrics_created_at ON stream_session_metrics (created_at);
```

---

## 8. Package Layouts

### `apps/model-worker` (implemented)

```text
apps/model-worker/
├── src/model_worker/
│   ├── __main__.py         # Uvicorn entrypoint (python -m model_worker)
│   ├── config.py           # Environment-backed Settings dataclass
│   ├── server.py           # FastAPI app: GET /healthz & WS /internal/v1/translate
│   ├── stream_protocol.py  # stream-v1 handshake, binary chunk decoder, TTS encoder
│   ├── streaming.py        # RingBuffer2D, WordStabilizer, StreamingWordModel backends
│   └── tts.py              # TtsSynthesizer protocol and StubTtsSynthesizer
└── tests/
    ├── test_server.py      # /healthz, SSE removal (404/405), TTS chunk length
    └── test_stream.py      # Ring buffer, stabilizer, WS handshake/stream/NaN/TTS tests
```

### `com.sawt.translation` (planned thin gateway slice in `apps/api`)

- `TranslationWebSocketConfig`: Registers `/api/v1/translations/stream` with JWT handshake interceptor.
- `TranslationProxyHandler`: Per-user concurrency guard, max frame size check (`32 KB`), zero-parse binary/text forwarding, `X-Request-Id` propagation, and idle/duration timeouts.
- `StreamMetricsRecorder`: Persists anonymized `stream_session_metrics` on session close.
