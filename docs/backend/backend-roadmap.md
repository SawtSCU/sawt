# Sawt – Backend Roadmap & Phase Architecture Overview

This document is the master 4-phase roadmap for the Sawt backend (`apps/api` and `apps/model-worker`). Detailed designs, entity-relationship diagrams, and Graduation Project (GP) defense rationales live in each phase's dedicated directory (`v1/`, `v2/`, etc.).

## Architecture Baseline: Vertical Slice Architecture

The Spring Boot API (`apps/api`) implements **Vertical Slice Architecture** ([v1/decisions-and-flows.md §1](v1/decisions-and-flows.md#1-vertical-slice-architecture)). Instead of splitting features across global technical folders (`controllers/`, `services/`, `repositories/`), each roadmap phase contributes self-contained feature slices under `com.sawt.<slice>`:

- **Slice Encapsulation:** Each slice owns its controllers/gRPC endpoints, domain services, DTOs, JPA entities, and package-private repositories.
- **Shared Kernel (`com.sawt.common`):** Strictly cross-cutting technical infrastructure (Security, JWT, Rate Limiting, Global Exceptions, Dual-Transaction Auditing, Transactional Outbox, Mail).
- **Phase-to-Slice Mapping:**
  - **Phase 1 (`V1`):** `com.sawt.auth`, `com.sawt.user`, `com.sawt.common` — [Design](v1/design.md) · [Decisions & Flows](v1/decisions-and-flows.md) · [Checklist](v1/checklist.md)
  - **Phase 2 (`V2`):** `com.sawt.sync`, `com.sawt.account` — [Design](v2/design.md) · [Decisions & Flows](v2/decisions-and-flows.md) · [Checklist](v2/checklist.md)
  - **Phase 3 (`V3`):** `com.sawt.translation` + Python `apps/model-worker`
  - **Phase 4 (`V4`):** `com.sawt.speech`, `com.sawt.model`

---

## Phase 1 – Accounts, Auth & Onboarding (`V1`)

**Goal:** Stand up the Spring Boot + PostgreSQL + RabbitMQ foundation, create the root `users` identity table, and unblock the Mobile team's Signup → Email Verification → Language Profile → 4-Step Armband Setup flow.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V1`–`V9`)** | `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, `audit_log`, `event_outbox`, `processed_email_events` |
| **Auth Endpoints** | `POST /api/v1/auth/{signup,login,refresh,logout,verify-email,resend-verification,forgot-password,reset-password}` *(+ `google` deferred post-V1)* |
| **User & Setup Endpoints** | `GET /api/v1/me`, `PATCH /api/v1/me`, `PATCH /api/v1/users/me/onboarding-profile`, `PATCH /api/v1/users/me/setup-status` |
| **Key Engineering Decisions** | **1.** Vertical Slice encapsulation · **2.** Argon2id (`64 MiB`, 3 iterations) · **3.** Bucket4j rate limiting & anti-enumeration · **4.** 256-bit SHA-256 one-time tokens with `FOR UPDATE` row locking · **5.** 15m JWT + 30d rotating refresh token families (zero grace reuse revocation) · **6.** `RS256` asymmetric JWTs with `kid` rotation & `/.well-known/jwks.json` · **7.** Server-enforced 4-step onboarding state machine · **8.** Android Keystore credential storage · **9.** Dual-transaction (`REQUIRED` vs. `REQUIRES_NEW`) audit logging & 90-day batch purge · **10.** Transactional Outbox (`SKIP LOCKED` + RabbitMQ publisher confirms + immediate payload scrubbing) |

- **Deep-Dive References:** [v1/decisions-and-flows.md](v1/decisions-and-flows.md) · [v1/design.md](v1/design.md) · [v1/checklist.md](v1/checklist.md)

---

## Phase 2 – Local-First Sync & Account Erasure (`V2`)

**Goal:** Enable offline-first device operation with deterministic LWW + tombstone synchronization across five user data types, protect third-party emergency contacts at rest, and provide staged account erasure.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V10`–`V18`)** | PowerSync-compatible `id UUID PRIMARY KEY` tables with indexed `user_id` (`ON DELETE CASCADE`): `phrase_groups`, `favorite_phrases`, `user_settings` (`id = user_id`), `emergency_config` (`id = user_id`), `emergency_contacts`, PowerSync publication (`V15`), `users.status`/`delete_after` (`V16`), `erasure_requests` (`V17`), and `event_outbox.user_id` (`V18`) *(note: `calibration_hints` is postponed)* |
| **Sync & Account Endpoints** | `POST /api/v1/sync/upload` (PowerSync upload connector), `GET /.well-known/jwks.json` (PowerSync JWT auth), `DELETE /api/v1/users/me`, `POST /api/v1/auth/cancel-deletion` |
| **Key Engineering Decisions** | **1.** PowerSync for real-time download streaming & new-device bootstrap + Spring Boot upload connector · **2.** Single-column `id UUID PRIMARY KEY` (UUIDv4 for collections, `CHECK (id = user_id)` for singletons) with `row.user_id == jwtUserId` guard · **3.** Whole-row LWW `(client_updated_at, device_id)` with `+5m` clamp / `-1y` reject · **4.** Atomic 100-op batch uploads, soft `group_id` references & per-user caps · **5.** Indefinite PostgreSQL tombstones for delete-vs-edit LWW (Sync Rules filter `AND deleted_at IS NULL`) · **6.** Standard `VARCHAR` `emergency_contacts` (TLS + disk encryption at rest) with immediate tombstone PII nulling (`ck_emergency_contacts_live`) · **7.** Open-Closed `ErasureStep` SPI with password re-authentication |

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
