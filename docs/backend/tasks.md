# Sawt (صوت) – Project Tasks

---

## Mobile

- [ ] **Phase 1 – Android Core App & Onboarding**
  - [ ] Implement the designed Phase 1 screens with mock data.
  - [ ] Implement `AuthState` persistence with the refresh token in Android Keystore and the access token in memory.
  - [ ] Add the token refresh interceptor and onboarding state routing.
  - [ ] Implement the Signup → Profile & Language → Connection → Calibration → Emergency Setup → Phone Compatibility flow.

- [ ] **Phase 2 – Local-First Sync Client**
  - [ ] Add `SyncOutbox` and `SyncCursor` to Room.
  - [ ] Build the background sync worker to push queued edits and pull server deltas.
  - [ ] Propagate deletions as tombstones and apply pulled changes locally.

- [ ] **Phase 3 – Streaming Translation Client**
  - [ ] Define the volatile `StreamSession` state machine.
  - [ ] Integrate the shared Rust preprocessing library through JNI / UniFFI.
  - [ ] Send preprocessed sEMG and IMU chunks every 100–200 ms.
  - [ ] Play TTS immediately on `FINAL_TEXT`.
  - [ ] Detect the approximately 3-second timeout and switch to the on-device fallback mode.

---

## Backend

- [ ] **Phase 1 – Spring Boot API Gateway (`apps/api`)**
  - [ ] Initialize the Spring Boot service with Spring Security and OAuth2 JWT authentication.
  - [ ] Add short-lived access tokens, rotating refresh tokens, TLS 1.3, and AES-256 encryption.
  - [ ] Create the Phase 1 PostgreSQL entities: `users`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, and `audit_log`.
  - [ ] Implement account endpoints: register, login, Google sign-in, refresh, logout, email verification, password recovery, and password reset.
  - [ ] Implement `PUT /api/v1/users/me/onboarding-profile`.
  - [ ] Implement ordered `PATCH /api/v1/users/me/setup-status` progression.
  - [ ] Add Argon2id password hashing and rate limiting on authentication endpoints.

- [ ] **Phase 2 – Local-First Sync API**
  - [ ] Create the Phase 2 PostgreSQL sequence and entities: `sync_server_seq`, `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts`, and `calibration_hints`.
  - [ ] Add user-scoped composite keys, `client_updated_at`, `server_seq`, and tombstone fields.
  - [ ] Apply AES-256-GCM column encryption to emergency contact data.
  - [ ] Implement `POST /api/v1/sync/{entity}/push` with batch handling and last-write-wins conflict resolution.
  - [ ] Implement `GET /api/v1/sync/{entity}/pull?cursor=` with deltas, tombstones, and `nextCursor`.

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
  - [ ] Set up the `Taskfile.yml` command surface (`just build`, `just test`, `just proto`, `just lint`).
  - [ ] Set up `buf` for Protobuf schema linting, formatting, and breaking-change detection.
  - [ ] Set up `uv` for the Python model-worker environment.
  - [ ] Configure `docker-compose.yml` for PostgreSQL, the Spring Boot API, and the Python gRPC worker stub.

- [ ] **Phase 1–3 – CI and Validation**
  - [ ] Add GitHub Actions path-filtered builds for the components in scope.
  - [ ] Add contract compatibility checks with `buf` and OpenAPI validation.
  - [ ] Add CI checks for preprocessing golden test vectors.
