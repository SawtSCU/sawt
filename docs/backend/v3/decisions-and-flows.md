# Backend V3: Real-Time ESL Streaming Decisions and Flows

This document is the engineering rationale and Graduation Project (GP) defense reference for Sawt's Phase 3 (`V3`) backend (`com.sawt.translation` + `apps/model-worker`). For each core mechanism, it explains **what the concept is**, **why Sawt needs it**, **how it is implemented and handled**, **why alternatives were rejected**, **trade-offs and failure modes**, and **step-by-step runtime flow diagrams**.

- **Structural blueprint, endpoints & protocol:** [design.md](design.md)
- **Implementation & verification tracker:** [checklist.md](checklist.md)
- **Earlier baselines:** [../v1/decisions-and-flows.md](../v1/decisions-and-flows.md) · [../v2/decisions-and-flows.md](../v2/decisions-and-flows.md)

## Contents

- [1. Binary WebSocket (`stream-v1`) over HTTP+SSE and gRPC](#1-binary-websocket-stream-v1-over-httpsse-and-grpc)
- [2. Dual-BLE Phone Alignment vs. Server Ring Buffer Split](#2-dual-ble-phone-alignment-vs-server-ring-buffer-split)
- [3. Word-by-Word Streaming with `partial` / `final` & Optional TTS](#3-word-by-word-streaming-with-partial--final--optional-tts)
- [4. Latest-Window-Only Backpressure & `WordStabilizer`](#4-latest-window-only-backpressure--wordstabilizer)
- [5. Pluggable `StreamingWordModel` Runtime (Scaling Path)](#5-pluggable-streamingwordmodel-runtime-scaling-path)
- [6. Privacy, Non-PII Metrics, & Graceful Fallback](#6-privacy-non-pii-metrics--graceful-fallback)
- [7. Runtime Session Flows](#7-runtime-session-flows)
- [8. Verification Results & Current Known Gaps](#8-verification-results--current-known-gaps)

---

## 1. Binary WebSocket (`stream-v1`) over HTTP+SSE and gRPC

### 1.1 What It Is
A single persistent full-duplex WebSocket connection carrying **raw binary `float16` frames** client → server and **compact JSON text frames** (plus optional binary PCM audio) server → client.

### 1.2 Problem & Context in Sawt
The earlier `esl-prep-v1` HTTP+SSE prototype required the phone to wait until a full gesture finished (including ~1–2.2 s of trailing silence), Base64-encode the entire window (+33% size overhead), open/send a large JSON HTTP POST, and stream audio back before moving on. That design cannot achieve `< 200 ms` live conversational feedback.

### 1.3 Our Decision & Handling Techniques
- Use **Binary WebSocket (`stream-v1`)** on both hops (`Android ↔ apps/api ↔ apps/model-worker`).
- Eliminate Base64 and JSON from sensor payloads: a 12-byte little-endian header (`<IIHH`) followed by row-major `float16` arrays decodes via zero-copy `np.frombuffer(..., dtype="<f2").astype(np.float32)`.
- Keep interactive API docs disabled on the internal worker endpoint.
- Keep `apps/api` as a **zero-parse pass-through gateway** (authenticates JWT once at upgrade, enforces limits, forwards raw frames).

### 1.4 Alternatives Considered & Why Rejected
- **HTTP+SSE per sign window (former prototype):** Adds end-of-sign quiet waiting delay (1–2.2 s), Base64 bloat, and repeated request parsing/validation on every hop. **Removed from `apps/model-worker`.**
- **gRPC Bidirectional Streaming end-to-end:** Strong typing and HTTP/2 multiplexing, but mobile cellular networks/proxies frequently drop long-lived HTTP/2 streams, and Protobuf codegen adds build complexity across Kotlin, Java, and Python. Can still be introduced later **internally** between worker and NVIDIA Triton (Phase 5).

### 1.5 Trade-offs & Failure Modes
- Manual backpressure and reconnection logic are required (mitigated by `WordStabilizer`, latest-window-only `asyncio.Event`, and exponential-backoff client reconnects).
- One TCP connection per active user at the gateway (acceptable for target concurrency; horizontal scaling uses standard WebSocket-capable load balancers).

---

## 2. Dual-BLE Phone Alignment vs. Server Ring Buffer Split

### 2.1 What It Is
Splitting buffering into two distinct jobs: a **short ~100 ms alignment buffer on the phone** and a **rolling context buffer / model state on the server**.

### 2.2 Problem & Context in Sawt
Sawt reads from **two separate BLE peripherals** with independent clocks and jitter:
- **BT-11 Armband:** 98-byte frames every 20 ms containing 10 time samples × 8 sEMG channels + 9-byte armband IMU + 4-byte device `timestamp_ms`.
- **XIAO-IMU:** 12-byte `<6h` packets with 6 IMU channels and **no device timestamp**.

### 2.3 Our Decision & Handling Techniques
- **Phone** reassembles BT-11 + XIAO packets, aligns them onto the phone's monotonic clock, performs signal filtering/normalization, and sends only the **new 50–100 ms delta chunk** (~0.9–1.0 KB).
- **Worker** appends each delta into a pre-allocated `float32` `RingBuffer2D` (or future RNN/Transformer hidden state) per session.
- **Handshake declares stream geometry** (`hz`, `channels`, `dtype`) so future sensor hardware changes do not break frame parsing.

### 2.4 Alternatives Considered & Why Rejected
- **Upload the full rolling 2–4 s window from the phone every 100 ms:** Wastes **20–40×** mobile uplink bandwidth re-sending overlapping history and inflates transmission latency on 4G/5G.
- **Stream raw unaligned BT-11 + XIAO packets directly to the server:** Forces the server to deal with BLE fragmentation, missing timestamps, and device-specific preprocessing coupling.

---

## 3. Word-by-Word Streaming with `partial` / `final` & Optional TTS

### 3.1 What It Is
Recognizing individual signs continuously as words with live revisable `partial` hypotheses and committed `final` events, spoken locally on Android by default.

### 3.2 Problem & Context in Sawt
Waiting for the end of a full multi-word sentence adds seconds of delay before anything is shown or spoken. At the same time, forcing every translation to synthesize and download server-side TTS audio slows down response delivery and adds server cost.

### 3.3 Our Decision & Handling Techniques
- Commit to **word-by-word streaming** using `partial` (live UI preview) and `final` (stable Arabic word trigger).
- Default `tts: false` in the `start` handshake: mobile speaks `final` words immediately using on-device TTS (or pre-cached clips for fixed phrases).
- Support optional `tts: true`: worker synthesizes audio in an independent `asyncio.Task` and streams binary frames (`<II` header `[wordId, chunkSeq]` + `pcm_s16le`) so TTS never delays the next word's inference.

### 3.4 Alternatives Considered & Why Rejected
- **Sentence-by-sentence only:** More natural Egyptian Arabic phrasing, but cannot speak until the signer completes the entire sentence. Note: the `partial` / `final` event contract remains forward-compatible if sentence refinement is added later.
- **Always-on server TTS:** Unnecessarily increases latency and bandwidth when Android already has fast on-device TTS.

---

## 4. Latest-Window-Only Backpressure & `WordStabilizer`

### 4.1 What It Is
A non-queuing inference scheduler paired with a stateful output filter that turns noisy hop-by-hop predictions into clean, deduplicated word events.

### 4.2 Problem & Context in Sawt
With continuous sliding-window inference:
1. If inference temporarily exceeds the chunk interval, queuing every incoming chunk causes latency to snowball into seconds.
2. Sliding across a single sign predicts the same word multiple hops in a row.

### 4.3 Our Decision & Handling Techniques
- **Latest-window-only scheduling:** Receiver appends incoming binary chunks to `RingBuffer2D` and calls `has_new_data.set()`. The inference task runs in a worker thread (`asyncio.to_thread`) on the latest buffer snapshot — intermediate chunks are folded in, never queued.
- **`WordStabilizer` rules:**
  1. Ignore `REST` / `BLANK` / `SILENCE` or predictions below `min_partial_conf` (`0.55`).
  2. Emit `partial` when the top class changes or confidence increases by `> 0.05`.
  3. Commit `final` once the same class wins `confirm_hops` (`2`) consecutive hops with confidence `>= min_final_conf` (`0.85`).
  4. Suppress duplicate commits for the same label until a `REST` / `BLANK` reset occurs.

### 4.4 Trade-offs & Failure Modes
- Without a trained `REST` / `TRANSITION` class in the model, long holds can flip predictions mid-gesture and emit multiple `final` words (confirmed in verification §8).

---

## 5. Pluggable `StreamingWordModel` Runtime (Scaling Path)

### 5.1 What It Is
A thin Python protocol (`StreamingWordModel`) isolating WebSocket framing, buffering, and stabilization from the underlying ML runtime.

### 5.2 Our Decision & Handling Techniques
```python
class StreamingWordModel(Protocol):
    model_version: str
    def accepts(self, spec: StreamSpec) -> tuple[bool, str | None]: ...
    def create_session_state(self, spec: StreamSpec) -> SessionState: ...
    def infer_step(self, state: SessionState) -> StepPrediction: ...
```

| Stage | Runtime Backend | Best For | Typical Latency |
| :--- | :--- | :--- | :---: |
| **Phase A (Built)** | Local Python (`EslBundleStreamingModel` / `StubStreamingModel`) | End-to-end streaming validation | **2–15 ms** (measured **3.7 ms**) |
| **Phase B (Planned)** | **ONNX Runtime** (FP16 / INT8) | Larger 1D-CNN / BiGRU / Conformer models on CPU or single GPU | 3–20 ms |
| **Phase C (Scale)** | **NVIDIA Triton Inference Server** (Stateful Sequence Batcher + gRPC) | Large GPU sequence models with KV-cache / hidden states + multi-user micro-batching | 5–30 ms under load |

Reusing ONNX Runtime and Triton avoids building custom GPU micro-batching or stateful sequence schedulers inside `apps/model-worker`.

---

## 6. Privacy, Non-PII Metrics, & Graceful Fallback

- **Zero sensitive logging:** Raw sEMG/IMU arrays, decoded Arabic words, and TTS PCM bytes are **never** logged or echoed in error payloads.
- **Anonymized metrics:** On session close, the worker logs only `request_id`, `session_id`, `reason`, `duration_ms`, `chunks`, `dropped`, `words`, `p50_ms`, and `p95_ms`.
- **Fail-safe client behavior:** `INVALID_FRAME`, `INFERENCE_FAILED`, `TTS_FAILED`, and `SESSION_TIMEOUT` error events let the Android app fall back cleanly to its on-device model or local TTS without dropping the conversation.

---

## 7. Runtime Session Flows

### 7.1 Happy Path & Optional TTS Flow

```mermaid
sequenceDiagram
    participant Phone as Android App
    participant GW as Thin Gateway (apps/api)
    participant Worker as Model Worker

    Phone->>GW: WSS Upgrade (Bearer JWT)
    GW->>GW: Verify JWT & session limit
    GW->>Worker: WS Connect /internal/v1/translate (X-Request-Id)
    Phone->>Worker: JSON {"type":"start","protocol":"stream-v1","semg":...,"imu":...,"tts":false}
    Worker-->>Phone: JSON {"type":"ready","sessionId":...,"modelVersion":...,"ttsAudio":null}

    loop Every 50–100 ms while signing
        Phone->>Worker: Binary Frame (12B header + float16 sEMG + IMU)
        Worker->>Worker: Append to RingBuffer2D & signal has_new_data
        Note over Worker: Latest-window-only infer_step (never queues)
        Worker-->>Phone: JSON {"type":"partial","wordId":1,"word":"أهلاً","gloss":"WAVE",...}
    end

    Worker-->>Phone: JSON {"type":"final","wordId":1,"word":"أهلاً","gloss":"WAVE","confidence":0.95}
    Note over Phone: Speaks immediately via on-device TTS

    opt If tts=true was requested on start
        Worker-->>Phone: Binary TTS Frame (wordId=1, chunkSeq=0, pcm_s16le)
        Worker-->>Phone: JSON {"type":"tts_done","wordId":1,"chunkCount":N}
    end

    Phone->>Worker: JSON {"type":"end"}
    Worker-->>Phone: JSON {"type":"ended","wordsFinalized":1}
    Worker-->>Phone: WS Close (1000)
```

### 7.2 `WordStabilizer` State Machine

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Partial: non-REST class >= min_partial_conf (0.55)
    Partial --> Idle: REST / below min_partial_conf
    Partial --> Partial: different class or conf += 0.05
    Partial --> Committed: same class for confirm_hops (2) & >= min_final_conf (0.85)
    Committed --> Committed: same class (duplicate suppressed)
    Committed --> Idle: REST / BLANK / SILENCE
```

---

## 8. Verification Results & Current Known Gaps

Retrained on `P01` dataset (80 train / 20 held-out test takes across `FIST`, `FIST_RAISE`, `FLAT_RAISE`, `WAVE`):
- **Model:** `esl-logreg-115a4de5`
- **Held-out full-window accuracy:** **20/20 (100.0%)**, macro-F1 = **1.000**
- **Live WebSocket replay (100 ms `float16` binary chunks):**

| Class | Chunks | Partials | Finals | Streamed Prediction | Direct Window | Infer Time | Result |
| :--- | :---: | :---: | :---: | :--- | :--- | :---: | :---: |
| `FIST` | 77 | 1 | 1 | `FIST` (`استنى لحظة`) | `FIST` (1.00) | 5.1 ms | **OK** |
| `FIST_RAISE` | 123 | 6 | 3 | `FIST` (`استنى لحظة`) | `FIST` (0.96) | 3.6 ms | **MISS** |
| `FLAT_RAISE` | 76 | 6 | 3 | `FLAT_RAISE` (`ممكن تساعدني؟`) | `FLAT_RAISE` (0.94) | 3.5 ms | **OK** |
| `WAVE` | 72 | 2 | 1 | `WAVE` (`أهلاً`) | `WAVE` (1.00) | 2.7 ms | **OK** |

**Mean inference latency:** **`3.7 ms` per hop**.

### Known Gaps to Resolve
1. **Missing `FIST_RAISE` mapping:** `contracts/esl/phrases.json` lacks `FIST_RAISE`, causing fallback to the raw English gloss.
2. **IMU channel count (15 ch vs. 6 ch):** `esl-logreg-115a4de5` requires both 6-ch XIAO and 9-ch BT-11 armband IMU (`arm_arm_ax_shape0` is the top feature). If mobile sends only 6-ch XIAO IMU, retrain with `--streams semg xiao`.
3. **Long-gesture window truncation (`FIST_RAISE` MISS):** A 12.3 s take exceeds the 4.0 s ring buffer, evicting the opening raise and leaving only the ending fist.
4. **No `REST / BLANK` class:** Long holds emitted multiple `final` events (`finals=3`). Production models must include a `REST / TRANSITION` class or use a streaming CTC/RNN-T head.
5. **Single-participant data (`P01` only):** Cross-signer generalization is unverified until `P02+` data is collected.
