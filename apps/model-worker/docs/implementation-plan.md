# Sawt Streaming Model Worker — Implementation Plan

This plan details the phased rollout of the `< 200 ms` continuous word-by-word WebSocket streaming architecture documented in [docs/backend/v3/design.md](../../../../../docs/backend/v3/design.md) and [decisions-and-flows.md](../../../../../docs/backend/v3/decisions-and-flows.md).

---

## Phase 1 — Wire Contract & Worker Streaming Core (`apps/model-worker`)

**Goal:** Stand up `WS /internal/v1/translate` with binary `float16` ingestion, ring buffering, latest-window-only backpressure, and a deterministic stub backend so Android and the gateway can integrate immediately.

### Deliverables
1. **Binary Protocol Module (`src/model_worker/stream_protocol.py`):**
   - `StreamSpec` (`start` handshake validation: `protocol == "stream-v1"`, sample rates, channel counts, `dtype == "f16"`, `tts: bool`).
   - `parse_binary_chunk(data: bytes, spec: StreamSpec)` decoding the 12-byte little-endian header (`<IIHH`) + `float16` sEMG/IMU arrays via `np.frombuffer` with finite-value and byte-length checks.
   - Binary TTS frame encoder (`<II` header + `pcm_s16le` payload).
2. **Ring Buffer & Stability Filter (`src/model_worker/streaming.py`):**
   - Fixed-capacity `float32` circular buffer per session (configurable window length, default 2.5 s).
   - `WordStabilizer` implementing `partial` emission, $K$-hop `final` commit, and post-commit cooldown/rest reset.
   - `StreamingWordModel` protocol + `StubStreamingModel` (and optional delay knob for latency testing).
3. **WebSocket Endpoint (`src/model_worker/server.py`):**
   - Add `WS /internal/v1/translate` and `GET /healthz`.
   - Separate receiver coroutine (appends chunks + sets `has_new_data`) from inference coroutine (latest-window-only backpressure).
   - Optional background TTS coroutine triggered on `final` events only when `tts=true`.
   - Clean disconnect / cancellation handling and structured non-PII session metrics logging.
4. **Tests (`tests/test_stream.py`):**
   - Handshake validation, malformed binary frame rejection (`NaN`, wrong length, oversized frame).
   - Continuous chunk streaming → `partial` → `final` → cooldown deduplication.
   - Backpressure test: slow inference model drops intermediate hops and always runs on latest data without unbounded queue growth.
   - Optional `tts=true` binary audio interleaving without blocking subsequent word inference.

### Acceptance Criteria
- `uv run pytest` and `uv run ruff check .` pass.
- Local loopback benchmark: chunk send → `final` JSON received in **< 25 ms** with `StubStreamingModel`.

---

## Phase 2 — Thin Pass-Through WebSocket Gateway (`apps/api`)

**Goal:** Expose `WSS /api/v1/translations/stream` in Spring Boot as a lightweight, zero-parse proxy to `apps/model-worker`.

### Deliverables
1. **WebSocket Route & Auth (`com.sawt.translation`):**
   - Validate JWT during the WebSocket handshake.
   - Enforce per-user concurrent stream limit (e.g., 1 active stream per user) and max binary frame size (`32 KB`).
   - Generate/propagate `X-Request-Id` to the worker.
2. **Zero-Parse Frame Forwarding:**
   - Forward binary and text frames directly between client and worker without deserializing sensor arrays.
   - Propagate close codes cleanly in both directions; enforce idle timeout (30 s).
3. **Metrics & Contract:**
   - Record anonymized session metrics (`session_duration_ms`, `words_finalized`, `p95_inference_ms`, `close_reason`) without storing user IDs, signals, or words.
   - Document the WebSocket endpoint and frame contract in `contracts/`.

### Acceptance Criteria
- Gateway adds **< 5 ms** median hop latency on localhost/Docker Compose.
- Unauthorized upgrades return `401`; oversized frames close cleanly with `1009` (Message Too Big).

---

## Phase 3 — Real Model Integration & ONNX Runtime (`apps/model-worker` + AI Team)

**Goal:** Replace the prototype `joblib` path with a production streaming word model running under **ONNX Runtime**.

### Deliverables
1. **AI Model Contract Alignment:**
   - Train word-by-word model on aligned preprocessed sEMG + IMU with either a `REST / TRANSITION` class or streaming CTC/RNN-T head.
   - Export model to ONNX (FP32/FP16/INT8) alongside metadata (`model_version`, expected `semg_ch`, `imu_ch`, `semg_hz`, `imu_hz`, `window_ms`, label-to-Arabic map).
2. **ONNX Streaming Adapter (`src/model_worker/onnx_model.py`):**
   - Implement `StreamingWordModel` backed by `onnxruntime.InferenceSession`.
   - Startup warmup pass before `/healthz` reports `ok`.
   - Thread tuning (`intra_op_num_threads=1`, multi-worker Uvicorn scaling) to avoid CPU contention.
3. **Offline Replay Benchmark:**
   - Replay recorded continuous signing sessions over the live WebSocket at real-time speed (`100 ms` chunks) and measure word error rate, duplicate rate, and p50/p95 chunk-to-word latency.

### Acceptance Criteria
- Model inference p95 **< 25 ms** on target CPU/GPU hardware.
- End-to-end chunk-to-word p95 **< 200 ms** on mobile network simulation.

---

## Phase 4 — Android Mobile Integration (`apps/android`)

**Goal:** Stream aligned 50–100 ms sensor chunks from BT-11 + XIAO and speak `final` Arabic words locally with minimal delay.

### Deliverables
1. **Dual-BLE Alignment Buffer:**
   - Collect BT-11 (20 ms frames) and XIAO-IMU notifications on Android monotonic time.
   - Align, preprocess, convert to `float16`, and flush every 50–100 ms.
2. **OkHttp Binary WebSocket Client:**
   - Send `start` handshake (`tts: false` by default), stream binary chunks, handle `partial` (live caption UI) and `final` (trigger Android on-device TTS immediately).
   - Automatic exponential-backoff reconnect on network drop; fallback to on-device model if offline or latency exceeds threshold.

### Acceptance Criteria
- Smooth live caption updates (`partial`) and immediate spoken Arabic words (`final`) with no repeated words or audio stutter.

---

## Phase 5 — Scaling for Large Models (Future / GPU)

**Goal:** Scale seamlessly when models grow to large Conformers / Transformers requiring GPUs.

### Deliverables
1. **Triton Inference Server Backend (`src/model_worker/triton_model.py`):**
   - Implement `StreamingWordModel` over Triton gRPC using Triton's **Stateful Sequence Batcher** (server-side hidden state / KV-cache + dynamic micro-batching across concurrent users).
2. **Horizontal Scaling & Load Testing:**
   - Load-test 50–200 concurrent WebSocket streams measuring p95 latency, memory per session, and GPU utilization.
   - Deprecate and remove the legacy `POST /internal/v1/translate` HTTP+SSE prototype once all clients have migrated to `stream-v1`.
