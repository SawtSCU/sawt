# Sawt – Backend Roadmap & Phase Architecture Overview

This document is the master 4-phase roadmap for the Sawt backend (`apps/api` and `apps/model-worker`). Detailed designs, entity-relationship diagrams, and Graduation Project (GP) defense rationales live in each phase's dedicated directory (`v1/`, `v2/`, etc.).

## Architecture Baseline: Vertical Slice Architecture

The Spring Boot API (`apps/api`) implements **Vertical Slice Architecture** ([v1/decisions-and-flows.md §1](v1/decisions-and-flows.md#1-vertical-slice-architecture)). Instead of splitting features across global technical folders (`controllers/`, `services/`, `repositories/`), each roadmap phase contributes self-contained feature slices under `com.sawt.<slice>`:

- **Slice Encapsulation:** Each slice owns its controllers/streaming endpoints, domain services, DTOs, JPA entities, and package-private repositories.
- **Shared Kernel (`com.sawt.common`):** Strictly cross-cutting technical infrastructure (Security, JWT, Rate Limiting, Global Exceptions, Dual-Transaction Auditing, Transactional Outbox, Mail).
- **Phase-to-Slice Mapping:**
  - **Phase 1 (`V1`):** `com.sawt.auth`, `com.sawt.user`, `com.sawt.common` — [Design](v1/design.md) · [Decisions & Flows](v1/decisions-and-flows.md) · [Checklist](v1/checklist.md)
  - **Phase 2 (`V2`):** `com.sawt.sync`, `com.sawt.account` — [Design](v2/design.md) · [Decisions & Flows](v2/decisions-and-flows.md) · [Checklist](v2/checklist.md)
  - **Phase 3 (`V3`):** `com.sawt.translation` + Python `apps/model-worker` — [Design](v3/design.md) · [Decisions & Flows](v3/decisions-and-flows.md) · [Checklist](v3/checklist.md)
  - **Phase 4 (`V4`):** `com.sawt.speech`, `com.sawt.model`

---

## Phase 1 – Accounts, Auth & Onboarding (`V1`)

**Goal:** Stand up the Spring Boot + PostgreSQL + RabbitMQ foundation, create the root `users` identity table, and unblock the Mobile team's Signup → Email Verification → Language Profile → 4-Step Armband Setup flow.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V1`–`V8`)** | `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `audit_log`, `event_outbox`, `processed_email_events` |
| **Auth Endpoints** | `POST /api/v1/auth/{signup,login,google,refresh,logout,verify-email,resend-verification,forgot-password,reset-password}` |
| **User & Profile Endpoints** | `GET /api/v1/me`, `PATCH /api/v1/me`, `PATCH /api/v1/users/me/onboarding-profile` |
| **Key Engineering Decisions** | **1.** Vertical Slice encapsulation · **2.** Argon2id (`64 MiB`, 3 iterations) · **3.** Bucket4j rate limiting & anti-enumeration · **4.** 256-bit SHA-256 one-time tokens with `FOR UPDATE` row locking · **5.** 15m JWT + 30d rotating refresh token families (zero grace reuse revocation) · **6.** `RS256` asymmetric JWTs with `kid` rotation & `/.well-known/jwks.json` · **7.** Hardware setup delegated to the Android client (account-level profile & email verification remain server-side) · **8.** Android Keystore credential storage · **9.** Dual-transaction (`REQUIRED` vs. `REQUIRES_NEW`) audit logging & 90-day batch purge · **10.** Transactional Outbox (`SKIP LOCKED` + RabbitMQ publisher confirms + immediate payload scrubbing) |

- **Deep-Dive References:** [v1/decisions-and-flows.md](v1/decisions-and-flows.md) · [v1/design.md](v1/design.md) · [v1/checklist.md](v1/checklist.md)

---

## Phase 2 – Local-First Sync & Account Erasure (`V2`)

**Goal:** Enable offline-first device operation with deterministic LWW + tombstone synchronization across five user data types, protect third-party emergency contacts at rest, and provide staged account erasure.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL (`V9`–`V17`)** | PowerSync-compatible `id UUID PRIMARY KEY` tables with indexed `user_id` (`ON DELETE CASCADE`): `phrase_groups`, `favorite_phrases`, `user_settings` (`id = user_id`), `emergency_config` (`id = user_id`), `emergency_contacts`, PowerSync publication (`V14`), `users.status`/`delete_after` (`V15`), `erasure_requests` (`V16`), and `event_outbox.user_id` (`V17`) *(note: `calibration_hints` is postponed)* |
| **Sync & Account Endpoints** | `POST /api/v1/sync/upload` (PowerSync upload connector), `GET /.well-known/jwks.json` (PowerSync JWT auth), `DELETE /api/v1/users/me`, `POST /api/v1/auth/cancel-deletion` |
| **Key Engineering Decisions** | **1.** PowerSync for real-time download streaming & new-device bootstrap + Spring Boot upload connector · **2.** Single-column `id UUID PRIMARY KEY` (UUIDv4 for collections, `CHECK (id = user_id)` for singletons) with `row.user_id == jwtUserId` guard · **3.** Whole-row LWW `(client_updated_at, device_id)` with `+5m` clamp / `-1y` reject · **4.** Atomic 100-op batch uploads, soft `group_id` references & per-user caps · **5.** Indefinite PostgreSQL tombstones for delete-vs-edit LWW (Sync Rules filter `AND deleted_at IS NULL`) · **6.** Standard `VARCHAR` `emergency_contacts` (TLS + disk encryption at rest) with immediate tombstone PII nulling (`ck_emergency_contacts_live`) · **7.** Open-Closed `ErasureStep` SPI with password re-authentication |

- **Deep-Dive References:** [v2/decisions-and-flows.md](v2/decisions-and-flows.md) · [v2/design.md](v2/design.md) · [v2/checklist.md](v2/checklist.md)

---

## Phase 3 – Real-Time Streaming Translation Slice (`V3`)

**Goal:** Prove the low-latency translation pipeline (Android Phone $\leftrightarrow$ Spring Boot SSE Gateway $\leftrightarrow$ Python AI Worker) authenticated with the Phase 1 JWT: one preprocessed sentence in, Arabic text and streamed TTS audio out.

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL** | `request_metrics` (anonymized latency: `eos_to_text_ms`, `eos_to_first_audio_ms`, `eos_to_tts_done_ms`, `worker_latency_ms`, outcome `status`; no user ID, signal or text) |
| **Contracts** | `POST /api/v1/translations` (`text/event-stream`) in `contracts/openapi.yml`: `TranslationRequest` (`featureVersion`, `semg`, `grid` signal streams) and the `final_text` / `tts_chunk` / `done` / `error` events |
| **Gateway & Worker** | `com.sawt.translation` (JWT, strict signal-only validation, 2 in-flight requests per user, transparent SSE relay, async metrics) $\leftrightarrow$ FastAPI worker (`apps/model-worker`) chaining translation and TTS in one stream, RAM-only |

### Key Architectural Decisions (Phase 3 Defense Rationale)
1. **Why one `POST` per sentence with a Server-Sent Events reply instead of bidirectional gRPC?**
   - The sign model classifies a whole segmented gesture; it has no incremental encoder that could start decoding while the user is still signing. A preprocessed sentence is ~100 KB and uploads in tens of milliseconds, so continuous 100–200 ms chunking would add a session protocol without saving time. SSE gives the same chat-style streaming of text and audio over the existing Spring MVC stack, JWT filter and OpenAPI contract, with no Protobuf toolchain, second port or gRPC-aware proxy. Revisit if an incremental streaming model ships. Details: [v3/decisions-and-flows.md](v3/decisions-and-flows.md).
2. **Why On-Device Signal Preprocessing (`libs/`) before Upload?**
   - Sending raw 8-channel sEMG + IMU waveforms couples the cloud API to raw hardware noise. Running band-pass/notch filtering and rest normalization on-device ensures identical inputs for both the **online cloud worker** and the **on-device fallback model**; the worker only extracts model-specific features.
3. **Why Signal-Only Payloads & Ephemeral RAM Processing?**
   - Translation requests carry biometric motion/muscle signals, not persistent chat logs. Keeping signals, text and audio strictly in volatile RAM and recording only anonymized latency in `request_metrics` preserves user privacy and keeps database I/O off the hot path.
4. **Why the ~3-Second Client Timeout to On-Device Fallback?**
   - In live face-to-face conversation, waiting more than 3 seconds for spoken Arabic breaks natural turn-taking. The timer starts when the phone detects the end of the sentence; if no `final_text` arrives in time, the Android client falls back to the local on-device model.

- **Deep-Dive References:** [v3/decisions-and-flows.md](v3/decisions-and-flows.md) · [v3/design.md](v3/design.md) · [v3/checklist.md](v3/checklist.md)

---

## Phase 4 – Model Manifest & Partner Speech (`V4`)

**Goal:** Deliver versioned, cryptographically verified on-device AI models to the phone and enable online Speech-to-Text (STT) and standalone Text-to-Speech (TTS) (`F5`, `F8`).

| Area | Delivers |
| :--- | :--- |
| **PostgreSQL & Storage** | `model_releases`, `manifest_publications` tables + S3/R2 `models/{model_id}/{version}/` bucket prefix |
| **Endpoints & RPCs** | `GET /api/v1/models/manifest`, `POST /api/v1/speech/stt`, `POST /api/v1/speech/tts` (worker speech-to-text and text-to-speech over the Phase 3 HTTP + SSE link) |

### Key Architectural Decisions (Phase 4 Defense Rationale)
1. **Why Cryptographically Signed Model Manifests + SHA-256 Checksums?**
   - Downloading neural network weights (`.tflite` / `.onnx`) from CDN/object storage over untrusted networks risks corrupted downloads or supply-chain tampering. The phone verifies both the **cryptographic signature** of the manifest JSON and the **SHA-256 digest** of the model binary before activating it on-device.
2. **Why Separate S3/R2 Object Storage from PostgreSQL?**
   - Multi-megabyte model binaries and audio blobs bloat PostgreSQL buffer caches and WAL replication. Storing metadata/versions in PostgreSQL while serving binaries from S3/R2 (via CDN/presigned URLs) keeps the relational database lean.
