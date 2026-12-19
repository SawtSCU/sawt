# Sawt Model Worker

Internal Binary WebSocket (`stream-v1`) service that translates continuous, preprocessed Egyptian Sign Language (ESL) sensor chunks into Arabic words in real time, with optional asynchronous server-side TTS.

## Documentation & Roadmap

- **[Backend V3 Design & Protocol](../../../../docs/backend/v3/design.md):** Full `< 200 ms` continuous word-by-word Binary WebSocket specification (`stream-v1`), phone-vs-gateway-vs-worker split, binary frame layout, optional async TTS, and `stream_session_metrics` schema.
- **[Backend V3 Decisions & Flows](../../../../docs/backend/v3/decisions-and-flows.md):** Engineering rationale, alternatives rejected, Mermaid sequence/state diagrams, verification results, and known gaps.
- **[Backend V3 Checklist](../../../../docs/backend/v3/checklist.md):** Implementation and verification status.
- **[Worker Implementation Plan](./docs/implementation-plan.md):** Phased rollout across `apps/model-worker`, thin WebSocket gateway (`apps/api`), ONNX/Triton runtimes, and Android.

## Responsibility

The model worker sits behind the thin Spring Boot WebSocket gateway (`apps/api`):

- **Continuous word streaming:** Accepts aligned 50–100 ms `float16` sEMG + IMU binary delta chunks, buffers them in a per-session circular buffer, runs inference with latest-window-only backpressure, and emits deduplicated `partial` and `final` Arabic words.
- **Optional server TTS:** By default (`tts: false`), mobile speaks `final` words using on-device TTS. When `tts: true`, the worker streams mono 16 kHz `pcm_s16le` audio chunks asynchronously so synthesis never blocks inference.
- **Strict boundary validation & privacy:** Validates handshake specs, frame sizes, and finite values; disables interactive OpenAPI/Swagger routes; and never logs raw signals, translated words, or audio bytes.

## Features

- **Binary WebSocket protocol (`stream-v1`):** 12-byte little-endian header (`<IIHH`) + raw `float16` sEMG and IMU rows (`np.frombuffer`, zero Base64/JSON signal overhead, 32 KB max frame guard).
- **Latest-window-only backpressure:** Never queues stale windows — if inference runs slower than the incoming chunk rate, intermediate chunks fold into the ring buffer and the next hop always runs on the latest snapshot.
- **Word stabilization (`WordStabilizer`):** Emits live `partial` captions while signing, commits `final` after consecutive confident hops, and suppresses duplicate commits until rest/cooldown.
- **Pluggable model runtime (`StreamingWordModel`):**
  - `EslBundleStreamingModel`: Loads a trained `esl_model.joblib` bundle from `tools/esl-model` (enforcing exact `scikit-learn` version match at startup) and maps gloss labels via `contracts/esl/phrases.json`.
  - `StubStreamingModel`: Deterministic stub used when `MODEL_BUNDLE_PATH` is unset.
- **Optional streaming TTS (`StubTtsSynthesizer`):** Streams ~100 ms (3,200-byte) `pcm_s16le` chunks tagged with `wordId` and `chunkSeq` when `tts: true`.
- **Non-PII session metrics:** Logs duration, chunks received/dropped, finalized word count, and p50/p95 inference time on session close.

## Project Structure

```text
apps/model-worker/
├── docs/
│   ├── streaming-architecture.md
│   └── implementation-plan.md
├── src/model_worker/
│   ├── __main__.py         # Uvicorn entrypoint (python -m model_worker)
│   ├── config.py           # Environment-backed Settings dataclass
│   ├── server.py           # FastAPI app: GET /healthz and WS /internal/v1/translate
│   ├── stream_protocol.py  # stream-v1 handshake, binary chunk decoder, TTS encoder
│   ├── streaming.py        # RingBuffer2D, WordStabilizer, StreamingWordModel backends
│   └── tts.py              # TtsSynthesizer protocol and StubTtsSynthesizer
├── tests/                  # Health, TTS, ring buffer, stabilizer, and WebSocket tests
├── Dockerfile              # Repo-root Docker build
├── pyproject.toml          # Dependencies, ruff, and pytest configuration
└── Taskfile.yml            # Local task shortcuts
```

## How to Use

From `apps/model-worker/` (requires Python `>=3.14` and `uv`):

```bash
task build   # or: uv sync
task run     # or: uv run python -m model_worker
task test    # or: uv run pytest
task lint    # or: uv run ruff check .
```

To run with a trained ESL model bundle:

```powershell
# PowerShell
$env:MODEL_BUNDLE_PATH = "models\esl_model.joblib"
uv run python -m model_worker
```

```bash
# Bash
MODEL_BUNDLE_PATH=models/esl_model.joblib uv run python -m model_worker
```

### Docker

Build from the **repository root**:

```bash
docker build -f apps/model-worker/Dockerfile -t sawt-model-worker .
docker run --rm -p 8000:8000 sawt-model-worker
```

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `WORKER_HOST` | `0.0.0.0` | Bind address for Uvicorn. |
| `WORKER_PORT` | `8000` | Port for Uvicorn. |
| `MODEL_BUNDLE_PATH` | unset | Path to `esl_model.joblib`. When unset, `StubStreamingModel` is used. |
| `PHRASES_PATH` | `contracts/esl/phrases.json` | JSON map of ESL gloss labels to Egyptian Arabic words. |
| `STUB_TRANSLATE_DELAY_MS` | `0` | Artificial inference delay (ms) in `StubStreamingModel`. |
| `STUB_TTS_FIRST_CHUNK_DELAY_MS` | `0` | Artificial delay (ms) before the first TTS chunk. |

## Endpoints

### `GET /healthz`

```json
{
  "status": "ok",
  "modelVersion": "stub-stream",
  "ttsEngine": "stub-tone"
}
```

### `WS /internal/v1/translate`

See [docs/backend/v3/design.md](../../../../docs/backend/v3/design.md) for the full `start` → `ready` → binary chunk → `partial` / `final` → optional binary TTS → `end` / `ended` contract.
