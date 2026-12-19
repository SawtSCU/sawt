# Android: Sign Translation (online + on-device)

The app turns one signed sentence into Egyptian Arabic text and speech. It tries the server first and falls back to the same model running on the phone. This page covers what is built in `apps/android`, how it works, and how to run and test it.

- **Server side and wire contract:** [docs/backend/v3/design.md](../backend/v3/design.md) · [decisions-and-flows.md](../backend/v3/decisions-and-flows.md) · [contracts/openapi.yml](../../contracts/openapi.yml) (`POST /translations`)
- **Model and reference pipeline:** [tools/esl-model](../../tools/esl-model/README.md)

## What it does

1. **Preprocess on the phone** (`com.sawt.android.esl.EslPrep`). Raw armband packets for one sentence window (BT-11 sEMG frames, XIAO IMU packets) go through clock alignment, a 20–200 Hz band-pass, 50 and 100 Hz notches, a 100 ms RMS envelope, PCHIP resampling onto a 50 Hz grid, and rest normalization. The result is an `esl-prep-v1` window: 500 Hz sEMG (8 channels) plus a 50 Hz grid (23 channels).
2. **Translate online** (`HttpTranslationApi`). `POST /api/v1/translations` with the window, then read the Server-Sent Events reply: `final_text`, `tts_chunk` × N, `done`, or `error`.
3. **Fall back on-device** (`OnDeviceTranslator`, `EslModel`). If the text does not arrive within **3 s**, or the server refuses or fails, the online call is cancelled and the on-device model classifies the same window.
4. **Speak** (`AudioTrackPlayer`, `AndroidLocalSpeech`). Server speech is PCM streamed straight into `AudioTrack` as it arrives. Offline text, or server text whose speech failed (`TTS_FAILED`, dropped connection), is spoken with Android text-to-speech (`ar-EG`).

`TranslationCoordinator` owns these rules and emits `Translating` → `Translated(source, speech)` or `Failed(reason)`.

## How it works

| Piece | File | Notes |
| :---- | :--- | :---- |
| Numerical routines | `esl/Dsp.kt` | Ports of `sosfiltfilt`, `filtfilt`, `lfilter_zi`, numpy `convolve(mode="same")`, `arange`, PCHIP, `median_filter(mode="reflect")` and `interp`. Each follows the scipy/numpy algorithm (padding, initial conditions, evaluation form), so results agree to rounding error |
| Preprocessing | `esl/EslPrep.kt` | `take_from_streams` + `prepare` + `payload_from_prepared`. Filter coefficients are hard-coded from scipy and checked against `filters.json` |
| Features + model | `esl/EslFeatures.kt`, `esl/EslModel.kt` | Segmentation and the 261 hand-crafted features (`esl.features`), then StandardScaler → logistic regression (`expit` for 2 classes, softmax for more) |
| Online client | `translation/HttpTranslationApi.kt` | OkHttp; SSE parsed line by line. Cancelling the flow cancels the HTTP call, so the server frees the slot |
| Decision logic | `translation/TranslationCoordinator.kt` | 3 s race, fallback, speech fallback |
| Wiring | `translation/TranslationModule.kt`, `MainActivity.kt` | API URL from `BuildConfig`; model from app storage (`esl_model.mobile.json`), else the demo model in debug builds |

**Why Kotlin for preprocessing now.** The architecture places preprocessing in a shared Rust library (`libs/preprocessing`), which does not exist yet. The Kotlin port keeps the wire format (`esl-prep-v1`) and is held to the Python reference by golden vectors. A later Rust library must pass the same vectors.

**The same model on both paths.** The server worker and the phone both rebuild the gesture from the window with the same rules (`esl.wire.prepared_from_payload`, `EslFeatures.segment`) and compute the same features. For a given window, the online and offline answers are the same model's answer.

## Shared files

| File | Produced by | Used by |
| :--- | :---------- | :------ |
| `contracts/esl/phrases.json` | AI / product (hand-edited) | Worker and app: sign label → Arabic text. Placeholder wording for now |
| `contracts/golden/esl-prep-v1/{filters,demo-model,fist,wave}.json` | `sawt-esl golden` | Android parity tests; debug-build sample windows and demo model |
| `esl_model.mobile.json` | `sawt-esl export-mobile --model models/esl_model.joblib` | The app's on-device model (copied to app storage; manifest download comes in Phase 4) |

`demo-model.json` is trained on **synthetic** windows. It exists for tests and the debug demo only and is never shipped in release builds.

## Run

1. Start the backend: `task dev` (API on `:8080`). Start the worker: `task worker:run`, or `docker build -f apps/model-worker/Dockerfile .` and run it on `127.0.0.1:8000`.
2. Install the debug build on an emulator: `task android:install`. Debug builds call `http://10.0.2.2:8080/api/v1/`, and cleartext is allowed to that host only.
3. Get an access token: `POST /api/v1/auth/login` with the seeded user (`task seed`), then paste the `accessToken` into the app.
4. Tap **FIST** or **WAVE**. The sample window runs through preprocessing and goes to the server; without a token or server, it falls back to the on-device model after 3 s, or at once if the request is refused. Turn on **On-device model only** to skip the server.

Release builds take the API from `-Psawt.apiBaseUrl=https://<host>/api/v1/`. Without it, the online path is off. Release builds include no sample windows; sentences will come from the armband once the BLE connection is built.

## Test

- `task android:test`:
  - `EslGoldenTest`: Kotlin vs Python on every stage (payload streams ≤ 1e-8 relative, segment exact, features and probabilities ≤ 1e-7).
  - `TranslationProtocolTest`: SSE parsing, event decoding, payload encoding.
  - `HttpTranslationApiTest`: request and streaming against MockWebServer, refusals.
  - `TranslationCoordinatorTest`: every branch on virtual time.
- `task android:lint`.
- After changing anything in `tools/esl-model` preprocessing or features: `sawt-esl golden` (from `tools/esl-model`), then `task android:test`.

## Not built yet

- The BLE armband connection and live sentence-end detection (the port of `esl.live.LiveRecognizer`). Until then, sentences come from the bundled sample windows.
- Sign-in, so the access token is pasted by hand in debug builds.
- Model download (Phase 4 manifest) to place `esl_model.mobile.json` in app storage.
