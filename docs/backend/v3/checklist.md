# Backend V3 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Protocol: [design.md](design.md) · Worker Implementation Plan: [../../../apps/model-worker/docs/implementation-plan.md](../../../apps/model-worker/docs/implementation-plan.md)

- [x] **Settle the Phase 3 streaming architecture decisions**
  - [x] Replace HTTP+SSE (`esl-prep-v1`) with Binary WebSocket (`stream-v1`) on `WS /internal/v1/translate` ([decisions-and-flows.md §1](decisions-and-flows.md#1-binary-websocket-stream-v1-over-httpsse-and-grpc)).
  - [x] Split buffering: short ~100 ms dual-BLE alignment buffer on phone; rolling context buffer/state on server ([decisions-and-flows.md §2](decisions-and-flows.md#2-dual-ble-phone-alignment-vs-server-ring-buffer-split)).
  - [x] Commit to word-by-word streaming (`partial` / `final`) with mobile-first TTS (`tts: false` default) and optional async server TTS ([decisions-and-flows.md §3](decisions-and-flows.md#3-word-by-word-streaming-with-partial--final--optional-tts)).
  - [x] Enforce latest-window-only backpressure and `WordStabilizer` deduplication ([decisions-and-flows.md §4](decisions-and-flows.md#4-latest-window-only-backpressure--wordstabilizer)).
  - [x] Define pluggable `StreamingWordModel` runtime (`Local` → `ONNX Runtime` → `NVIDIA Triton`) ([decisions-and-flows.md §5](decisions-and-flows.md#5-pluggable-streamingwordmodel-runtime-scaling-path)).

- [x] **Implement `apps/model-worker` streaming core & remove legacy SSE**
  - [x] `src/model_worker/stream_protocol.py`: `start` handshake validation, 12-byte `<IIHH` binary `float16` decoder, finite checks, 32 KB guard, TTS binary frame encoder.
  - [x] `src/model_worker/streaming.py`: `RingBuffer2D`, `WordStabilizer`, `StreamingWordModel`, `StubStreamingModel`, `EslBundleStreamingModel`, `load_phrases()`.
  - [x] `src/model_worker/server.py`: `GET /healthz` and `WS /internal/v1/translate` with `ended` ack and non-PII session close metrics.
  - [x] Remove dead SSE code (`payload.py`, `translator.py`, `test_payload.py`, `test_translator.py`, `conftest.py`, and `POST /internal/v1/translate`).
  - [x] Retrain `esl-logreg-115a4de5` on `P01` dataset (20/20 held-out full-window accuracy, 3.7 ms mean inference).
  - [x] Pass `uv run pytest -v` (11/11) and `uv run ruff check .`.

- [ ] **Resolve model & vocabulary gaps discovered during verification** ([decisions-and-flows.md §8](decisions-and-flows.md#8-verification-results--current-known-gaps))
  - [ ] Add Egyptian Arabic text for `FIST_RAISE` in `contracts/esl/phrases.json`.
  - [ ] Decide final IMU stream spec (15 ch XIAO+armband vs. 6 ch XIAO-only retrain).
  - [ ] Add a `REST / TRANSITION` class (or streaming CTC/RNN-T head) to prevent duplicate `final` emissions on long holds.
  - [ ] Address > 4 s gesture truncation (e.g., larger buffer, activity-bounded slicing, or stateful sequence model).
  - [ ] Collect multi-participant data (`P02+`) and evaluate cross-participant accuracy.

- [ ] **Implement thin WebSocket gateway in `apps/api` (`com.sawt.translation`)**
  - [ ] Register `WSS /api/v1/translations/stream` with JWT handshake auth, `X-Request-Id` propagation, `1` active stream/user cap, `32 KB` max frame size, and idle/max-duration timeouts.
  - [ ] Zero-parse binary/text pass-through proxy to `WS /internal/v1/translate`.
  - [ ] Add Flyway migration for `stream_session_metrics` ([design.md §7](design.md#7-phase-delta-schema-stream_session_metrics)) and record anonymized metrics on session close.

- [ ] **Integrate Android client (`apps/android`)**
  - [ ] Dual-BLE alignment buffer (BT-11 + XIAO) emitting 50–100 ms `float16` binary delta chunks.
  - [ ] OkHttp WebSocket client handling `partial` live captions, `final` on-device TTS playback, optional `tts: true`, reconnects, and offline fallback.

- [ ] **Upgrade model runtime for larger models (future scaling)**
  - [ ] Add `ONNX Runtime` adapter implementing `StreamingWordModel` with startup warmup.
  - [ ] Add `NVIDIA Triton` gRPC adapter (Stateful Sequence Batcher + dynamic GPU micro-batching) and load-test 50–200 concurrent streams.
