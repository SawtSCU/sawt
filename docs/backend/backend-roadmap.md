# Sawt – Backend Phased Plan (Versioned Migrations)

---

## Phase 1 – Accounts, Auth & Onboarding (`V1`)

**Goal:** Stand up the Spring Boot API + PostgreSQL foundation, create the root `users` entity that all later tables reference, and unblock the Mobile team's Signup → Phone/Language → 4-Step Setup flow.

| Area                     | Delivers                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| ------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V1`)**    | `users`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, `audit_log`                                                                                                                                                                                                                                                                                                                                                                                           |
| **REST Endpoints**       | `POST /api/v1/auth/register` (`firstName`, `lastName`, `email`, `password`, `passwordConfirm`, `device` with client-generated `deviceId`), `POST /api/v1/auth/login` (with `device.deviceId`), `POST /api/v1/auth/google` (optional in P1; with `device.deviceId`), `POST /api/v1/auth/refresh` (with rotation & family reuse revocation), `POST /api/v1/auth/logout`, `POST /api/v1/auth/verify-email`, `POST /api/v1/auth/forgot-password`, `POST /api/v1/auth/reset-password` |
| **Onboarding Endpoints** | `PUT /api/v1/users/me/onboarding-profile` (`phoneNumber`, `language` → `SETUP_PENDING`), `PATCH /api/v1/users/me/setup-status` (enforces exact order: `connection` → `calibration` → `emergency_setup` → `phone_compatibility` → `COMPLETED`)                                                                                                                                                                                                                                    |
| **Security & Infra**     | Spring Security OAuth2 JWT (`sub`, `did`, `scope`, `kid`), Argon2id password hashing, Bucket4j in-memory rate limiting on `/api/v1/auth/*`                                                                                                                                                                                                                                                                                                                                       |
| **Mobile Logic**         | `AuthState` persistence (Keystore refresh token, in-memory access token), token refresh interceptor, onboarding state routing                                                                                                                                                                                                                                                                                                                                                    |

**Exit criteria:** A user can register, complete the post-signup phone/language step, step through the 4 setup stages in order, log in, and rotate/revoke refresh tokens.

---

## Phase 2 – Local-First Sync & Account Data Rights (`V2`)

**Goal:** Build the LWW (last-write-wins) + tombstone sync engine on top of the authenticated `users` table from Phase 1, and give users control over their account data (export and deletion) as soon as synced personal data exists.

| Area                  | Delivers                                                                                                                                                                                                                                                            |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V2`)** | Global `sync_server_seq` sequence + synced tables with PK `(user_id, id)`: `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts` (AES-256-GCM column encryption), `calibration_hints`; plus `erasure_requests`             |
| **REST Endpoints**    | `POST /api/v1/sync/{entity}/push` (accepts batch of `{id, payload, clientUpdatedAt, deleted}`, resolves LWW conflicts against stored `client_updated_at`), `GET /api/v1/sync/{entity}/pull?cursor=` (returns delta rows where `server_seq > cursor` + `nextCursor`) |
| **Account Endpoints** | `GET /api/v1/me/export` (profile, setup state, all synced data), `DELETE /api/v1/users/me` (fresh re-auth required; revokes sessions; cascading hard delete of the user and every table that references `users`)                                                    |
| **Mobile Logic**      | `SyncOutbox` & `SyncCursor` in Room, background sync worker pushing queued local edits when online and pulling deltas; export-first prompt, account deletion flow and clean local database reset                                                                    |

**Exit criteria:**

- Two devices logged into the same account converge on Favorites, Settings, Emergency Contacts, and Calibration Hints using `client_updated_at` LWW, and deletions propagate cleanly as tombstones.
- `GET /api/v1/me/export` returns all of the user's account and synced data.
- `DELETE /api/v1/users/me` removes the user and all dependent rows from PostgreSQL, invalidates the user's sessions, and is recorded in `erasure_requests`.
- The deletion path is built so that later phases only add to it (S3 prefixes and new tables in Phase 5).

---

## Phase 3 – Real-Time Streaming Translation Slice (`V3`)

**Goal:** Prove the low-latency streaming pipeline (Phone $\leftrightarrow$ Spring gRPC Gateway $\leftrightarrow$ Python gRPC Worker) authenticated with the real Phase 1 JWT.

| Area                   | Delivers                                                                                                                                                                                                                               |
| ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V3`)**  | `request_metrics` (anonymized latency histograms: `first_chunk_to_eos_ms`, `eos_to_text_ms`, `eos_to_tts_ms`, `worker_latency_ms`)                                                                                                     |
| **Protobuf Contracts** | `TranslateChunkRequest`, `TranslateChunkResponse`, `PreprocessedChunk`, `CalibrationValues`, `ErrorInfo`, and `ModelWorker.StreamTranslate` + `TextToSpeech` in `contracts/proto` (signal-only, zero context hints, zero confirm mode) |
| **Python Worker**      | gRPC stub worker maintaining per-`session_id` state in RAM, emitting canned Egyptian Arabic text + neural TTS audio chunks immediately upon `is_sentence_end = true`                                                                   |
| **Spring Gateway**     | gRPC `sawt.translation.v1.TranslationService/StreamTranslate` (bidirectional Protobuf stream), JWT validation (`translate` scope), seq/version validation and backpressure                                                             |
| **Mobile Logic**       | Volatile `StreamSession` state machine, 100–200 ms chunk sender, immediate TTS playback on `FINAL_TEXT`, ~3s timeout detector switching to `ONDEVICE` fallback                                                                         |

**Note:** The AI team has not started, so the worker stays a stub in this phase. The ~3s fallback is tested against a placeholder on-device model.

**Exit criteria:** Mobile (or a test client) streams preprocessed sEMG+IMU chunks over gRPC `sawt.translation.v1.TranslationService/StreamTranslate`, receives immediate Arabic text and audio upon sentence completion, and records gateway/worker latency in `request_metrics`.

---

## Phase 4 – Model Manifest & Partner Speech (`V4`)

**Goal:** Deliver versioned on-device models to the phone and enable online Speech-to-Text / standalone Text-to-Speech (F5, F8).

| Area                  | Delivers                                                                                                                                                                    |
| --------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V4`)** | `model_releases`, `manifest_publications`                                                                                                                                   |
| **Storage (S3/R2)**   | `models/{model_id}/{version}/` bucket prefix + cryptographic manifest signing                                                                                               |
| **Endpoints & RPCs**  | `GET /api/v1/models/manifest`, `POST /api/v1/speech/stt` with gRPC streaming for live audio, `POST /api/v1/speech/tts`; Worker adds `StreamSpeechToText` and `SpeechToText` |
| **Mobile Logic**      | `InstalledModel` downloader (verifies signature + SHA-256 before activation), partner speech capture with low-clarity warning banner                                        |

**Exit criteria:** The app verifies and downloads an on-device model from the signed manifest, and partner speech is transcribed with confidence and low-quality flags.

---

## Phase 5 – E2EE Backup, Consent & Erasure Extension (`V5`)

**Goal:** Add zero-knowledge cloud history backup and opt-in training data collection, and extend the Phase 2 erasure and export flows to cover all new Phase 5 data and storage.

| Area                  | Delivers                                                                                                                                                                          |
| --------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V5`)** | `backup_chunks`, `consents`, `training_samples`, `translation_feedback`                                                                                                           |
| **Storage (S3/R2)**   | `backups/{user_id}/{seq}` (ciphertext only) and `training/{sample_id}` (pseudonymous)                                                                                             |
| **REST Endpoints**    | `POST /api/v1/backups/upload-url`, `POST /api/v1/backups/confirm`, `GET /api/v1/backups/latest`, `DELETE /api/v1/backups`, `PUT /api/v1/consents/{type}`, `POST /api/v1/feedback` |
| **Erasure Extension** | `DELETE /api/v1/users/me` additionally deletes all `backups/` and `training/` objects for the user; `GET /api/v1/me/export` additionally includes backup metadata and consents    |
| **Mobile Logic**      | `BackupState` client-side AES-256-GCM encryption (PIN/passphrase KDF), consent toggles                                                                                            |

**Exit criteria:** Encrypted backup chunks upload and restore without the server ever seeing keys; `DELETE /api/v1/users/me` now also deletes all S3/R2 objects for that user, and revoking `AI_IMPROVEMENT` consent deletes the user's training samples.

---

## Phase 6 – Live Phone Calls, Dictionary & Push (`V6`)

**Goal:** Layer on F11 (Live Sign-to-Voice Phone Calls), F9 (Sign Dictionary), and F8b (FCM push notifications – optional / post-MVP). (Note: The model manifest gains `dictionary[]` in Phase 6.)

| Area                  | Delivers                                                                                                                                                    |
| --------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **PostgreSQL (`V6`)** | `dictionary_entries`, `dictionary_videos` (manifest gains `dictionary[]`; push is optional / post-MVP and uses `devices.push_token` from `V1`)              |
| **Streaming & REST**  | gRPC `sawt.calls.v1.CallTranslationService/StreamInCallSession` (`CallSignChunkRequest`, `CallDownlinkAudio`, `CallCaptionEvent`), `GET /api/v1/dictionary` |
| **Push**              | FCM sender using `devices.push_token`; an endpoint for the app to register and update its push token                                                        |
| **Mobile Logic**      | In-call translation UI and call gRPC stream client, dictionary video caching, FCM token registration and notification handling                              |

**Not considered yet:** Injecting synthesized audio into a cellular call's uplink and capturing its downlink on Android (third-party app access). Feasibility is not assessed, so this phase covers the backend call stream only. The mobile audio path is an open item.

**Exit criteria:**

- **F11 (calls, backend stream):** A test client opens `StreamInCallSession`, streams sign chunks and downlink audio frames, and receives translated voice frames and live `CallCaptionEvent` captions. Nothing from the call is recorded or persisted on the server. End-to-end phone-call audio injection is not part of these criteria (not considered yet).
- **F9 (dictionary):** `GET /api/v1/dictionary?topic=&cursor=` returns paged, topic-grouped entries with a video URL and SHA-256; the app downloads a clip, verifies the checksum and plays it offline.
- **F8b (push, optional / post-MVP):** The app registers its FCM token on its `devices` row, the backend sends a push to that device, and a revoked device or deleted account stops receiving pushes.
