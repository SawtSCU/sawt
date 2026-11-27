# Sawt (صوت) – Project Tasks

---

## Mobile

- [ ] **Phase 1 – Android Core App & Onboarding**
  - [ ] Implement the designed Phase 1 screens with mock data.
  - [ ] Implement `AuthState` persistence with the refresh token in Android Keystore and the access token in memory.
  - [ ] Add the token refresh interceptor and onboarding state routing.
  - [ ] Implement the Signup → Profile & Language → Connection → Calibration → Emergency Setup → Phone Compatibility flow.

- [ ] **Phase 2 – Local-First Sync Client (Room + PowerSync)**
  - [ ] Integrate the PowerSync Kotlin SDK with Room (initialize Room schema before PowerSync starts).
  - [ ] Wire the PowerSync connector to `POST /api/v1/sync/upload` using Phase 1 JWT auth and device ID.
  - [ ] Expose Room DAO `Flow`s and PowerSync sync status (`synced`, `pending`, `offline`) to Compose via repositories/ViewModels.

- [ ] **Phase 3 – Streaming Translation Client**
  - [ ] Define the volatile `StreamSession` state machine.
  - [ ] Integrate the shared Rust preprocessing library through JNI / UniFFI.
  - [ ] Send preprocessed sEMG and IMU chunks every 100–200 ms.
  - [ ] Play TTS immediately on `FINAL_TEXT`.
  - [ ] Detect the approximately 3-second timeout and switch to the on-device fallback mode.

---

## Backend

> All backend components in `apps/api` are implemented using **Vertical Slice Architecture** (`com.sawt.<slice>`) and shared infrastructure under `com.sawt.common`. Refer to [AGENTS.md](../../AGENTS.md) and [docs/architecture.md](../architecture.md).

- [x] **Phase 1 – Core Backend V1 (`com.sawt.auth`, `com.sawt.user`, `com.sawt.common`)**
  - [x] Implement V1 Flyway schema (`users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, `audit_log`, `event_outbox`), `com.sawt.auth`, `com.sawt.user`, and `com.sawt.common` (Argon2id, HS256 JWT, Bucket4j in-memory rate limiting, audit logging, outbox + RabbitMQ + SMTP/Thymeleaf mail, and slice/E2E tests).
  - [ ] Finish remaining [V1 checklist](v1/checklist.md) gaps: asymmetric JWT signing (`RS256`/`ES256`), CORS configuration in `SecurityConfig`, and _(post-V1)_ `POST /api/v1/auth/google`.

- [ ] **Phase 2 – Local-First Sync API (`com.sawt.sync` & `com.sawt.account` slices)**
  - [ ] Create the Phase 2 PostgreSQL tables (`V9`–`V15`): `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts`, `erasure_requests`, and `event_outbox.user_id` *(with `calibration_hints` postponed)*.
  - [ ] Use PowerSync-compatible single-column `id UUID PRIMARY KEY` (`CHECK (id = user_id)` for singletons), indexed `user_id`, `client_updated_at`, `last_modified_device_id`, and `deleted_at` tombstones (with immediate PII nulling on `emergency_contacts`).
  - [ ] Implement `POST /api/v1/sync/upload` (PowerSync upload connector) with whole-row LWW (`+5m` clamp / `-1y` reject), ownership checks, and per-user caps.
  - [ ] Configure PowerSync Sync Rules (`WHERE user_id = bucket.user_id AND deleted_at IS NULL`) and expose `/.well-known/jwks.json` for custom JWT auth.
  - [ ] Implement `GET /api/v1/me/export` and `DELETE /api/v1/users/me` (`ExportContributor` & `ErasureStep` SPIs).

- [ ] **Phase 3 – API & Service Contracts**
  - [ ] Maintain OpenAPI specifications for the Phase 1–2 REST endpoints.
  - [ ] Define `TranslateChunkRequest`, `TranslateChunkResponse`, `PreprocessedChunk`, `CalibrationValues`, and `ErrorInfo`.
  - [ ] Define the `ModelWorker.StreamTranslate` and `TextToSpeech` Protobuf RPCs.
  - [ ] Enforce signal-only payloads with no context hints and no confirm-mode fields.

- [ ] **Phase 3 – Streaming Gateway**
  - [ ] Add the Phase 3 `request_metrics` PostgreSQL entity for anonymized latency metrics.
  - [ ] Implement gRPC `sawt.translation.v1.TranslationService/StreamTranslate` with bidirectional Protobuf streaming.
  - [ ] Validate the Phase 1 JWT and `translate` scope for the gRPC stream.
  - [ ] Add sequence/version validation and backpressure handling.

- [ ] **Phase 3 – gRPC Worker Gateway Integration**
  - [ ] Implement the gRPC streaming client for `StreamTranslate` and `TextToSpeech`.
  - [ ] Create a stub Python worker with per-session in-memory state.
  - [ ] Return canned Egyptian Arabic text and TTS audio when `is_sentence_end` is received.
  - [ ] Wire the end-to-end gateway and worker flow in Docker Compose.

---

## DevOps

- [ ] **Phase 1 – Monorepo Scaffolding & Build System**
  - [ ] Configure the root Gradle multi-project build covering `apps/android` and `apps/api`.
  - [ ] Set up the `Taskfile.yml` command surface (`task build`, `task test`, `task proto`, `task lint`).
  - [ ] Set up `buf` for Protobuf schema linting, formatting, and breaking-change detection.
  - [ ] Set up `uv` for the Python model-worker environment.
  - [ ] Configure `docker-compose.yml` for PostgreSQL, the Spring Boot API, and the Python gRPC worker stub.

- [ ] **Phase 1–3 – CI and Validation**
  - [ ] Add GitHub Actions path-filtered builds for the components in scope.
  - [ ] Add contract compatibility checks with `buf` and OpenAPI validation.
  - [ ] Add CI checks for preprocessing golden test vectors.
