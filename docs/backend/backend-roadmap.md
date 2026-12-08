# Sawt – Backend Roadmap & Phase Architecture Overview

This document is the master 6-phase roadmap for the Sawt backend (`apps/api` and `apps/model-worker`). Detailed designs, entity-relationship diagrams, and Graduation Project (GP) defense rationales live in each phase's dedicated directory (`v1/`, `v2/`, etc.).

## Architecture Baseline: Vertical Slice Architecture

The Spring Boot API (`apps/api`) implements **Vertical Slice Architecture** ([v1/decisions-and-flows.md §1](v1/decisions-and-flows.md#1-vertical-slice-architecture)). Instead of splitting features across global technical folders (`controllers/`, `services/`, `repositories/`), each roadmap phase contributes self-contained feature slices under `com.sawt.<slice>`:

- **Slice Encapsulation:** Each slice owns its controllers/gRPC endpoints, domain services, DTOs, JPA entities, and package-private repositories.
- **Shared Kernel (`com.sawt.common`):** Strictly cross-cutting technical infrastructure (Security, JWT, Rate Limiting, Global Exceptions, Dual-Transaction Auditing, Transactional Outbox, Mail).
- **Phase-to-Slice Mapping:**
  - **Phase 1 (`V1`):** `com.sawt.auth`, `com.sawt.user`, `com.sawt.common` — [Design](v1/design.md) · [Decisions & Flows](v1/decisions-and-flows.md) · [Checklist](v1/checklist.md)
  - **Phase 2 (`V2`):** `com.sawt.sync`, `com.sawt.account` — [Design](v2/design.md) · [Decisions & Flows](v2/decisions-and-flows.md) · [Checklist](v2/checklist.md)
  - **Phase 3 (`V3`):** `com.sawt.translation` + Python `apps/model-worker`
  - **Phase 4 (`V4`):** `com.sawt.speech`, `com.sawt.model`
  - **Phase 5 (`V5`):** `com.sawt.backup`, `com.sawt.consent`
  - **Phase 6 (`V6`):** `com.sawt.dictionary`, `com.sawt.call`, `com.sawt.notification`

---

## Phase 1 – Accounts, Auth & Onboarding (`V1`)

**Goal:** Stand up the Spring Boot + PostgreSQL + RabbitMQ foundation, create the root `users` identity table, and unblock the Mobile team's Signup → Email Verification → Language Profile → 4-Step Armband Setup flow.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V1`–`V8`)** | `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, `audit_log`, `event_outbox` |
| **Auth Endpoints** | `POST /api/v1/auth/{signup,login,refresh,logout,verify-email,resend-verification,forgot-password,reset-password}` *(+ `google` deferred post-V1)* |
| **User & Setup Endpoints** | `GET /api/v1/me`, `PATCH /api/v1/me`, `PATCH /api/v1/users/me/onboarding-profile`, `PATCH /api/v1/users/me/setup-status` |
| **Key Engineering Decisions** | **1.** Vertical Slice encapsulation · **2.** Argon2id (`64 MiB`, 3 iterations) · **3.** Bucket4j rate limiting & anti-enumeration · **4.** 256-bit SHA-256 one-time tokens with `FOR UPDATE` row locking · **5.** 15m JWT + 30d rotating refresh token families (zero grace reuse revocation) · **6.** `RS256` asymmetric JWTs with `kid` rotation & `/.well-known/jwks.json` · **7.** Server-enforced 4-step onboarding state machine · **8.** Android Keystore credential storage · **9.** Dual-transaction (`REQUIRED` vs. `REQUIRES_NEW`) audit logging & 90-day batch purge · **10.** Transactional Outbox (`SKIP LOCKED` + RabbitMQ publisher confirms + immediate payload scrubbing) |

- **Deep-Dive References:** [v1/decisions-and-flows.md](v1/decisions-and-flows.md) · [v1/design.md](v1/design.md) · [v1/checklist.md](v1/checklist.md)

---

## Phase 2 – Local-First Sync & Account Data Rights (`V2`)

**Goal:** Enable offline-first device operation with deterministic LWW + tombstone synchronization across five user data types, protect third-party emergency contacts at rest, and provide staged account erasure *(GDPR data export `GET /api/v1/me/export` is postponed to Phase 5)*.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V9`–`V15`)** | PowerSync-compatible `id UUID PRIMARY KEY` tables with indexed `user_id` (`ON DELETE CASCADE`): `phrase_groups`, `favorite_phrases`, `user_settings` (`id = user_id`), `emergency_config` (`id = user_id`), `emergency_contacts`, `erasure_requests`, and `event_outbox.user_id` *(note: `calibration_hints` is postponed)* |
| **Sync & Account Endpoints** | `POST /api/v1/sync/upload` (PowerSync upload connector), `GET /.well-known/jwks.json` (PowerSync JWT auth), `DELETE /api/v1/users/me`, `POST /api/v1/auth/cancel-deletion` *(postponed: `GET /api/v1/me/export`)* |
| **Key Engineering Decisions** | **1.** PowerSync for real-time download streaming & new-device bootstrap + Spring Boot upload connector · **2.** Single-column `id UUID PRIMARY KEY` (UUIDv4 for collections, `CHECK (id = user_id)` for singletons) with `row.user_id == jwtUserId` guard · **3.** Whole-row LWW `(client_updated_at, device_id)` with `+5m` clamp / `-1y` reject · **4.** Atomic 100-op batch uploads, soft `group_id` references & per-user caps · **5.** Indefinite PostgreSQL tombstones for delete-vs-edit LWW (Sync Rules filter `AND deleted_at IS NULL`) · **6.** Standard `VARCHAR` `emergency_contacts` (TLS + disk encryption at rest) with immediate tombstone PII nulling (`ck_emergency_contacts_live`) · **7.** Open-Closed `ErasureStep` SPI with password re-authentication (`ExportContributor` SPI postponed to Phase 5) |

- **Deep-Dive References:** [v2/decisions-and-flows.md](v2/decisions-and-flows.md) · [v2/design.md](v2/design.md) · [v2/checklist.md](v2/checklist.md)

---

## Phase 3 – Real-Time Streaming Translation Slice (`V3`)

**Goal:** Prove the low-latency streaming pipeline (Android Phone $\leftrightarrow$ Spring Boot gRPC Gateway $\leftrightarrow$ Python AI Worker) authenticated with the Phase 1 JWT.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL** | `request_metrics` (anonymized latency histograms: `first_chunk_to_eos_ms`, `eos_to_text_ms`, `eos_to_tts_ms`, `worker_latency_ms`) |
| **Protobuf Contracts** | `TranslateChunkRequest`, `TranslateChunkResponse`, `PreprocessedChunk`, `CalibrationValues`, `ErrorInfo`, and `ModelWorker.StreamTranslate` + `TextToSpeech` in `contracts/proto` |
| **Gateway & Worker** | Spring gRPC `sawt.translation.v1.TranslationService/StreamTranslate` (bidirectional stream, JWT validation, sequence/version check, backpressure) $\leftrightarrow$ Python gRPC worker maintaining per-`session_id` RAM state |

### Key Architectural Decisions (Phase 3 Defense Rationale)
1. **Why Bidirectional gRPC + Protobuf instead of REST or WebSockets?**
   - Sign translation streams continuous 100–200 ms sensor windows while receiving incremental token/audio responses. **gRPC over HTTP/2** provides compact binary Protobuf serialization (much smaller and faster to parse than JSON over WebSockets), native bidirectional streaming, built-in flow control/backpressure, and strongly typed code generation across **Kotlin (Android)**, **Java (Spring Gateway)**, and **Python (AI Worker)**.
2. **Why On-Device Rust Signal Preprocessing (`libs/`) before Streaming?**
   - Streaming raw 8-channel sEMG + 6-axis IMU waveforms wastes mobile battery/bandwidth and couples the cloud API to raw hardware noise. Running bandpass/notch filtering and windowing on-device in a shared native library ensures identical feature vectors for both the **online cloud worker** and the **on-device fallback model**.
3. **Why Signal-Only Payloads & Ephemeral RAM Sessions?**
   - Translation streams carry biometric motion/muscle signals, not persistent chat logs. Keeping worker session buffers strictly in volatile RAM and recording only anonymized latency histograms in `request_metrics` preserves user privacy and minimizes hot-path database I/O.
4. **Why the ~3-Second Client Timeout to On-Device Fallback?**
   - In live face-to-face conversation, waiting more than 3 seconds for spoken Arabic breaks natural turn-taking. If cellular jitter delays the gRPC stream beyond ~3s, the Android client seamlessly falls back to the local on-device model.

---

## Phase 4 – Model Manifest & Partner Speech (`V4`)

**Goal:** Deliver versioned, cryptographically verified on-device AI models to the phone and enable online Speech-to-Text (STT) and standalone Text-to-Speech (TTS) (`F5`, `F8`).

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL & Storage** | `model_releases`, `manifest_publications` tables + S3/R2 `models/{model_id}/{version}/` bucket prefix |
| **Endpoints & RPCs** | `GET /api/v1/models/manifest`, `POST /api/v1/speech/stt`, `POST /api/v1/speech/tts`, `StreamSpeechToText`, `SpeechToText` |

### Key Architectural Decisions (Phase 4 Defense Rationale)
1. **Why Cryptographically Signed Model Manifests + SHA-256 Checksums?**
   - Downloading neural network weights (`.tflite` / `.onnx`) from CDN/object storage over untrusted networks risks corrupted downloads or supply-chain tampering. The phone verifies both the **cryptographic signature** of the manifest JSON and the **SHA-256 digest** of the model binary before activating it on-device.
2. **Why Separate S3/R2 Object Storage from PostgreSQL?**
   - Multi-megabyte model binaries and audio blobs bloat PostgreSQL buffer caches and WAL replication. Storing metadata/versions in PostgreSQL while serving binaries from S3/R2 (via CDN/presigned URLs) keeps the relational database lean.

---

## Phase 5 – E2EE Backup, Consent & Erasure Extension (`V5`)

**Goal:** Add zero-knowledge cloud conversation history backups and opt-in training data collection, and plug new storage steps into the Phase 2 export and erasure pipelines.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL & Storage** | `backup_chunks`, `consents`, `training_samples`, `translation_feedback` + S3/R2 prefixes `backups/{user_id}/{seq}` and `training/{sample_id}` |
| **REST Endpoints** | `POST /api/v1/backups/upload-url`, `POST /api/v1/backups/confirm`, `GET /api/v1/backups/latest`, `DELETE /api/v1/backups`, `PUT /api/v1/consents/{type}`, `POST /api/v1/feedback`, `GET /api/v1/me/export` *(postponed from Phase 2)* |

### Key Architectural Decisions (Phase 5 Defense Rationale)
1. **Why Client-Side Zero-Knowledge E2EE for Backups vs. Standard Server-Readable Storage in Phase 2?**
   - In Phase 2, `emergency_contacts` is stored as standard server-readable `VARCHAR` columns (protected by TLS and disk encryption at rest) so the backend can assemble a single-click GDPR JSON export directly.
   - In Phase 5, **conversation history backups** contain deeply personal daily dialogues that the server never needs to inspect. The Android client derives an AES-256-GCM key locally from the user's backup PIN/passphrase (via Argon2id KDF) and uploads **ciphertext only** directly to S3/R2 via presigned URLs. Even a full server + S3 compromise cannot read user conversations.
2. **Why Presigned S3/R2 Upload URLs (`upload-url` $\rightarrow$ `confirm`)?**
   - Streaming multi-megabyte encrypted backup chunks through the Spring Boot JVM wastes API memory and bandwidth. The two-step presigned URL flow lets the phone upload directly to S3/R2 and then commit the metadata row (`backup_chunks`) in PostgreSQL upon completion.
3. **Why Pseudonymous `sample_id` for Opt-In AI Training Data?**
   - Training samples (`training/{sample_id}`) are gated by explicit `AI_IMPROVEMENT` consent (`consents` table). Revoking consent or calling `DELETE /api/v1/users/me` triggers a new `ErasureStep` ([v2/decisions-and-flows.md §7.3.A](v2/decisions-and-flows.md#a-open-closed-cross-slice-spi-exportcontributor--erasurestep)) that purges the user's S3/R2 backup and training objects without modifying Phase 2's core `ErasureService`.

---

## Phase 6 – Live Phone Calls, Dictionary & Push (`V6`)

**Goal:** Layer on `F11` (Live Sign-to-Voice Phone Calls), `F9` (Egyptian Sign Language Dictionary), and `F8b` (FCM Push Notifications — optional / post-MVP).

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL** | `dictionary_entries`, `dictionary_videos` (model manifest gains `dictionary[]`; push uses `devices.push_token` from `V1`) |
| **Streaming & REST** | `sawt.calls.v1.CallTranslationService/StreamInCallSession`, `GET /api/v1/dictionary?topic=&cursor=`, FCM push token update endpoint |

### Key Architectural Decisions (Phase 6 Defense Rationale)
1. **Why Strictly Ephemeral In-Call Translation (`StreamInCallSession`)?**
   - Recording or persisting audio/captions from a two-party phone call introduces severe wiretapping and privacy liabilities. The backend call stream processes sign chunks and downlink audio frames strictly in memory and persists **nothing** after the call disconnects.
2. **Why Cursor-Paginated Sign Dictionary with Checksummed Video Clips?**
   - Sign language dictionary videos are static educational assets. Delivering them with cursor pagination and SHA-256 checksums allows the Android app to cache clips locally for offline viewing without re-downloading.
3. **Known Platform Boundary (Android Cellular Uplink):**
   - Third-party Android apps cannot directly inject synthesized audio into a standard cellular GSM call uplink on unrooted consumer devices without OS/telecom-level routing (e.g., VoIP/WebRTC in-app calling or hardware loopback). Phase 6 therefore scopes `StreamInCallSession` as the backend real-time duplex translation stream, keeping the mobile telephony carrier path decoupled.
