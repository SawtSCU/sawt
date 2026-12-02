# Sawt (صوت) – High-Level Architecture Decisions

Oct 19, 2026 · @omar

## System overview

The phone owns sensing, speech and personal data and can translate offline; the cloud runs the large models behind a Spring Boot API.

## Technology stack

The stack is native on the phone, Java on the API, and Python only where the models live.

| Component               | Technology                                                                                                                                              | Why                                                                                                           |
| ----------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------- |
| Android app             | Kotlin, Jetpack Compose, Room, foreground service for BLE, in-context warning banners | Best BLE reliability, background streaming, silent emergency SMS, offline TTS |
| Preprocessing library   | Rust shared library (`libs/preprocessing`), JNI / UniFFI bindings                                                                                       | Runs on mobile only; guarantees identical signal math to AI training pipelines with zero server preprocessing |
| On-device model runtime | Not chosen yet; candidates LiteRT, ONNX Runtime Mobile, ExecuTorch, behind one runtime interface                                                        | BiLSTM and CTC conversion and low-end phone speed must be benchmarked first                                   |
| Speech output           | Android on-device TTS for Egyptian Arabic; server neural TTS online                                                                                     | work offline; online voice is higher quality                                                                  |
| Speech input            | Server speech-to-text on the GPU worker online; Android SpeechRecognizer offline                                                                        | Matches the requirements doc                                                                                  |
| API gateway             | Java, Spring Boot, Spring Security with OAuth2 (JWT tokens), TLS 1.3                                                                                    | Accounts, OAuth2 auth, sync, right-to-erasure account deletion, model downloads, routing to worker            |
| Model worker            | Python, gRPC server, PyTorch or ONNX on GPU                                                                                                             | Translation (BiLSTM + CTC), speech-to-text and server neural TTS next to the models                           |
| Database                | PostgreSQL + PowerSync                                                                                                                                  | Users, devices, favorites, settings, right-to-erasure cascade support; PowerSync streams user-scoped changes to Android Room/SQLite           |
| Object storage          | S3-compatible bucket \|\| R2 Bucket                                                                                                                     | On-device model files                                                                                         |
| Armband                 | Hardware undecided, but it has an IMU beside the EMG electrodes; hardware-agnostic BLE GATT contract with EMG and IMU streams                           | Open decision, see the last section                                                                           |
| Contracts               | Protobuf with buf; OpenAPI for REST                                                                                                                     | Versioned, checked for breaking changes in CI                                                                 |
| Build                   | Gradle multi-project, task (Taskfile), buf, uv                                                                           | Native Android and Spring builds, one command surface                                                         |
| CI/CD                   | GitHub Actions with path filters                                                                                                                        | Each component builds only when it changes                                                                    |
| AI training             | Separate repository, Python                                                                                                                             | Datasets and checkpoints stay out of the product repo                                                         |

## Team responsibilities

**Mobile**

- Android app (Kotlin + Jetpack Compose), Bluetooth link to the armband, and all UI screens.
- Signal preprocessing via shared native Rust library (`libs/preprocessing`), on-device streaming model runtime, local database (Room with immediate hard delete logic), in-context hardware warning banners, audio playback (server neural TTS stream online, on-device Android TTS offline), SMS and GPS.
- Confirmation modal framework for destructive operations.
- Connectivity, latency timeout monitor (~3s), and device capability checks that choose the mode.

**AI**

- Data collection plan: many signers, several sessions, repeated armband placement.
- Streaming BiLSTM + CTC model architecture for the server and a compressed small model for the phone, evaluated separately.
- Preprocessing pipeline specification and golden test vectors (raw sensor input and expected preprocessed features) to validate `libs/preprocessing` in CI.
- Gesture control models for armband session inputs (start and stop gestures, continuous sign activity detection) and false-trigger suppression.
- Evaluation on new users, reported as word error rate and as the share of fully correct sentences.
- Speech-to-text model selection (F5).

**Backend**

- One unified GPU model worker hosting translation (BiLSTM + CTC streaming decoder), speech-to-text (F5), and server neural TTS for Egyptian Arabic.
- Spring Boot API gateway managing accounts, OAuth2 (JWT tokens), sync, right-to-erasure cascade deletion, and model manifest downloads.
- Model hosting and versioned downloads for the app via object storage.
- Production security: TLS 1.3 / HTTPS for in-transit encryption and OAuth2/JWT token authorization.
- Strict sensor privacy enforcement: zero persistent storage of raw high-frequency signals or camera feeds.
- Basic monitoring of delay and errors.

## Communication and contracts

Three links carry data, and each has one versioned contract: BLE to the phone, streaming/REST from the phone, gRPC to the worker.

| Link                                             | Protocol                                                            | Payload                                                                                                                                     | Notes                                                                                                                                                                                                                                                               |
| ------------------------------------------------ | ------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Armband to phone                                 | BLE GATT, custom EMG service                                        | NOT DECIDED                                                                                                                                 | NOT DECIDED (see decision #21 (armband hardware)).                                                                                                                                                                                                                  |
| Phone to API: accounts, sync, downloads, erasure | REST with OpenAPI over TLS 1.3                                      | JSON (REST / OpenAPI 3.1), Bearer JWT tokens. DTOs for auth, onboarding, sync, manifest, speech, and erasure.                               | HTTPS over TLS 1.3, Bearer JWT authorization. Governed by contracts/openapi.yml. Covers account lifecycle, onboarding state machine, LWW sync, signed manifest downloads, and right-to-erasure cascade.                                                             |
| Phone to API: translation                        | gRPC bidirectional streaming over HTTP/2 with Protobuf over TLS 1.3 | Real-time stream of preprocessed EMG and IMU chunks (`TranslateChunkRequest`), calibration normalization values, sentence completion flag   | Preprocessed on mobile only by `libs/preprocessing`. Signal chunks are streamed continuously during signing to reduce end-to-end latency. Translation inference is signal-only; context hints (location, topics, keywords) are strictly excluded from the contract. |
| API to worker                                    | gRPC client/bidirectional streaming                                 | Streamed protobuf signal chunks                                                                                                             | Methods: StreamTranslate (streaming chunks $\rightarrow$ translated Arabic text upon end-of-sentence flag), SpeechToText, TextToSpeech (server neural TTS).                                                                                                         |
| Phone to object storage                          | HTTPS download, signed manifest                                     | Model files                                                                                                                                 | The app checks the manifest version and checksum before activating a model.                                                                                                                                                                                         |

## System flow

The phone continuously cleans and extracts features from the EMG and IMU stream via `libs/preprocessing` and streams these preprocessed chunks in real time to the server over a persistent connection. The model's incremental encoder ingests frames on the fly as the user signs. When the user finishes the sentence (signified by an armband gesture or natural signing pause), an end-of-sentence flag triggers the decoder, which emits the final Egyptian Arabic text immediately to the translation display screen and returns the synthesized neural TTS audio stream. The phone immediately renders the translated text on screen and plays synthesized speech upon sentence completion with zero confirm mode and zero auto-speak delay. If the streaming connection drops or server latency exceeds the fallback threshold (~3 seconds), the phone falls back seamlessly to the local on-device streaming model and Android on-device TTS.

**Preprocessing on mobile only via shared library.** Preprocessing runs strictly on the mobile device only, executed by the shared native Rust library (`libs/preprocessing`) integrated into Android via JNI / UniFFI bindings. The server performs zero preprocessing on translation requests.

## Data placement and offline modes

The phone is the source of truth for everything personal; the cloud holds accounts, synced settings/favorites, and model files the phone downloads.

| Data                                                | Phone                                  | Cloud                                 | note                                                                                 |
| --------------------------------------------------- | -------------------------------------- | ------------------------------------- | ------------------------------------------------------------------------------------ |
| Conversation history                                | Yes, Room (local-only, hard delete)    | No                                    | Stays on-device only.                                                                |
| Favorite phrases                                    | Yes                                    | Yes, synced per record                | Low sensitivity.                                                                     |
| Settings (contacts, emergency message, preferences) | Yes                                    | Yes, synced                           | Emergency contacts are sensitive.                                                    |
| Calibration profile                                 | Yes                                    | Local-only (cloud sync postponed)     | Band placement changes, so a restored profile needs a quick channel check.           |
| Preprocessed EMG and IMU features                   | Buffered during a sentence             | Ephemeral RAM only during translation | Never persisted on the server.                                                       |
| Accounts and devices                                | OAuth2 token cache                     | PostgreSQL                            | OAuth2 JWT auth over TLS 1.3; subject to complete right-to-erasure cascade deletion. |
| On-device models                                    | Downloaded copies                      | Object storage with a signed manifest | Versioned, checksummed.                                                              |

## Sync design

Sync is local-first: Room on the phone is the source of truth, and the app works the same with or without a connection.

- **Favorites and settings.** Synced via **PowerSync** (streaming downloads & bootstrap from PostgreSQL) paired with a Spring Boot upload connector (`POST /api/v1/sync/upload`). Each record uses a single `id` UUID PK (`id = user_id` for singletons) and whole-row LWW `(client_updated_at, device_id)` with `+5m` future clamping. Deletions create server-side tombstones (with immediate PII nulling on `emergency_contacts`) while PowerSync Sync Rules filter `deleted_at IS NULL` so deleted rows vanish from all devices.
- **Right-to-erasure (Phase 2).** Delivered in Phase 2 (`com.sawt.account`) via `DELETE /api/v1/users/me` (step-up password re-authentication, `erasure_requests` tracking, pending outbox cancellation, session revocation, and PostgreSQL cascade purge accompanied by a local database reset) and `POST /api/v1/auth/cancel-deletion` using the `ErasureStep` cross-slice SPI.
- **Models.** One-way download from the signed manifest, over Wi-Fi by default.

## Repositories, build and CI/CD

The product lives in one monorepo built with Gradle, task (Taskfile) and buf; AI training lives in its own repository and ships versioned models.

```plain
sawt/                      (product monorepo)
  contracts/               protobuf, OpenAPI, signal spec, golden test vectors
  apps/android/            Kotlin, Compose (Gradle)
  apps/api/                Java, Spring Boot (Gradle)
  apps/model-worker/       Python, gRPC (uv)
  libs/preprocessing       Rust preprocessing library
  firmware/                armband firmware, once hardware is chosen
  infra/                   Docker Compose, Kubernetes manifests, CI
  docs/                    architecture, ADRs, requirements
  Taskfile.yml                 one command surface: build, test, proto, lint

sawt-ai/                   (separate repo)
  data, training, evaluation, export; publishes versioned model artifacts
```

- **Build tool.** Gradle builds Android and Spring natively with one protobuf setup. `task` (Taskfile) wraps commands, and `buf` lints contracts and blocks breaking changes. Bazel was rejected: its setup cost and Android friction outweigh its cross-language caching for a team this size. Revisit only if builds become slow.
- **Model release path.** The AI repo's CI exports a model, uploads it to object storage, and updates the signed manifest. The monorepo only consumes the manifest.
- **CI.** GitHub Actions with path filters. Contract checks (buf breaking, golden vectors) run on every change.

## Backend API Architecture (`apps/api`)

The Spring Boot backend API (`apps/api`) is structured around **Vertical Slice Architecture** (Package by Feature / Slice) rather than traditional horizontal technical layering.

### Rationale & Design Principles

Traditional layered architecture organizes code into technical tiers (`controllers/`, `services/`, `repositories/`, `models/`), forcing every feature to be fragmented across multiple folders and creating high coupling across technical boundaries. In contrast, Vertical Slice Architecture groups code around business features and capabilities:

```mermaid
flowchart TD
    subgraph TraditionalLayered["Traditional Layered Architecture (Rejected)"]
        direction TB
        C["Controllers / Web Layer"]
        S["Services / Business Layer"]
        R["Repositories / Data Access Layer"]
        E["Entities / Models"]
        C --> S --> R --> E
    end

    subgraph VerticalSlices["Vertical Slice Architecture (Chosen)"]
        direction LR
        subgraph AuthSlice["auth slice"]
            AC["AuthController"]
            AS["AuthService"]
            AR["RefreshTokenRepo"]
            AE["RefreshToken"]
        end
        subgraph UserSlice["user slice"]
            UC["UserController"]
            US["OnboardingService"]
            UR["UserRepo"]
            UE["User / Profile"]
        end
        subgraph SyncSlice["sync slice"]
            SC["SyncController"]
            SS["SyncEngineService"]
            SR["SyncRepos"]
            SE["SyncEntities"]
        end
        subgraph Common["common / shared"]
            Sec["Security & JWT"]
            Ex["Global Exceptions"]
            Cfg["Configs & Auditing"]
        end
        AuthSlice -.-> Common
        UserSlice -.-> Common
        SyncSlice -.-> Common
    end
```

- **Feature Cohesion**: All code related to a specific domain or use case (HTTP endpoints, DTOs, business rules, persistence logic, queries, and validation) resides together in the same slice package.
- **Low Coupling & Isolation**: Slices evolve, refactor, and can be removed independently with minimal ripple effects.
- **Explicit Shared Infrastructure**: Cross-cutting concerns (Security filter chain, JWT authentication provider, global exception handling, base configurations, shared auditing) are isolated under `com.sawt.common`.
- **Inter-Slice Communication**: Slices communicate with each other exclusively through clean public interfaces, internal domain events, or shared IDs—never by directly querying or mutating another slice's internal JPA repositories or entities.

### Package Structure

```plain
apps/api/src/main/java/com/sawt/
├── SawtApiApplication.java
│
├── common/                             # Cross-cutting infrastructure & shared kernel
│   ├── config/                         # Spring configuration (JPA Auditing, Redis, WebMvc, OpenAPI)
│   ├── security/                       # SecurityFilterChain, JWT filter, token utilities, UserPrincipal
│   ├── exception/                      # GlobalExceptionHandler (@ControllerAdvice), ErrorResponse DTO
│   └── audit/                          # Audit logging listeners and utilities
│
├── auth/                               # Phase 1: Authentication & Token Lifecycle slice
│   ├── AuthController.java             # REST endpoints (/api/v1/auth/*)
│   ├── AuthService.java                # Signup, login, refresh, logout, password reset logic
│   ├── TokenService.java               # JWT minting and refresh token rotation logic
│   ├── RefreshToken.java               # JPA Entity for refresh token family/rotation
│   ├── OneTimeToken.java               # JPA Entity for email verification & password reset
│   ├── RefreshTokenRepository.java     # Spring Data JPA Repository
│   ├── OneTimeTokenRepository.java     # Spring Data JPA Repository
│   └── dto/                            # Request/Response records (SignupRequest, LoginResponse, etc.)
│
├── user/                               # Phase 1: User Profile & Onboarding slice
│   ├── UserController.java             # REST endpoints (/api/v1/users/me/*)
│   ├── UserService.java                # User retrieval and profile management
│   ├── OnboardingService.java          # 4-step setup progression enforcement
│   ├── User.java                       # Root User entity
│   ├── UserProfile.java                # Profile entity (name, preferred language, role)
│   ├── SetupProgress.java              # Onboarding progress state entity
│   ├── Device.java                     # Registered mobile/paired devices entity
│   ├── UserRepository.java             # Spring Data JPA Repository
│   ├── SetupProgressRepository.java    # Spring Data JPA Repository
│   └── dto/                            # OnboardingProfileRequest, SetupStatusRequest, etc.
│
├── sync/                               # Phase 2: Local-First Sync slice (PowerSync upload connector)
│   ├── SyncController.java             # POST /api/v1/sync/upload connector endpoint
│   ├── SyncUploadService.java          # Whole-row LWW conflict resolution, tombstones, per-user caps
│   ├── model/                          # Synced entities (PhraseGroup, FavoritePhrase, UserSettings, EmergencyConfig, EmergencyContact)
│   ├── repository/                     # Synced entity repositories
│   └── dto/                            # UploadBatchRequest, UploadBatchResponse
│
├── account/                            # Phase 2: Staged Account Erasure slice
│   ├── AccountController.java          # DELETE /api/v1/users/me, POST /api/v1/auth/cancel-deletion
│   ├── ErasureService.java             # Step-up auth, erasure_requests tracking & ErasureStep pipeline
│   └── spi/                            # ErasureStep open-closed SPI
│
├── translation/                        # Phase 3: Streaming Translation Gateway slice
│   ├── TranslationGrpcService.java     # Bidirectional streaming gRPC service
│   ├── TranslationSessionManager.java  # Active streaming translation sessions
│   ├── RequestMetrics.java             # Anonymized latency metrics entity
│   └── RequestMetricsRepository.java   # Metrics persistence
│
└── speech/                             # Phase 4: Partner Speech & Model Manifest slice
    ├── SpeechController.java           # STT / TTS REST endpoints
    ├── ModelManifestController.java    # Signed manifest delivery
    └── dto/                            # Manifest & speech DTOs
```

## Deployment, security and privacy

**Deployment.** Docker Compose on one cloud GPU VM runs the Spring API, the Python worker, PostgreSQL and a TLS reverse proxy for development and the demo. Kubernetes manifests in `infra/` are the production path, so the same images move over unchanged.

**Security baseline (OAuth2, TLS 1.3):**

- OAuth2 framework with short-lived JWT access tokens and rotating, revocable refresh tokens.
- TLS 1.3 enforced across all external network transport and API communications.
- Passwords hashed with Argon2id (64 MiB, 3 iterations; no bcrypt fallback), never stored in plain form.
- Email verification, password reset, and rate limiting on auth endpoints, plus a cap of 2 concurrent translation sessions per user.
- Right-to-erasure (Phase 2): staged account erasure (`DELETE /api/v1/users/me`) with step-up password verification, pending outbox cancellation, session revocation, and PostgreSQL cascade purge via the `ErasureStep` SPI.
- HTTPS/TLS 1.3 everywhere; raw signals are never persisted on the server.

**Privacy rules carried from the requirements.** History and precise location stay on the phone. Model inference is strictly signal-only (synchronized 8-channel sEMG and 6-axis IMU) and never transmits location, topics, or context hints to the translation pipeline.

## Decision log

The log contains twenty-three decisions: twenty-one are resolved and two are deferred (on-device runtime and armband hardware).

| #   | Decision                                             | Chosen                                                                                                            | Alternatives rejected                                   | Main reason                                                                                                                                                                                                                                  |
| --- | ---------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 1   | Mobile stack                                         | Native Kotlin + Compose                                                                                           | Flutter, React Native                                   | BLE, DSP, on-device ML and silent SMS are native work; iOS cannot send SMS silently                                                                                                                                                          |
| 2   | Preprocessing location                               | Phone only, via shared Rust library (`libs/preprocessing`)                                                        | Server-side preprocessing, dual native codebases        | Parity guaranteed by shared library and golden test vectors; eliminates server compute load                                                                                                                                                  |
| 3   | Translation payload                                  | Real-time streaming chunks over persistent connection (gRPC)                                                      | Whole-sentence single batch request                     | Streaming allows the model encoder to process features incrementally as the user signs, reducing end-to-end latency so translation emits immediately when signing completes                                                                  |
| 4   | Hosting                                              | Containerized cloud GPU VM                                                                                        | University server, serverless                           | GPU access and a realistic deployment                                                                                                                                                                                                        |
| 5   | Backend language                                     | Java, Spring Boot                                                                                                 | Go, Node                                                | Team choice                                                                                                                                                                                                                                  |
| 6   | API to worker                                        | gRPC streaming                                                                                                    | HTTP/JSON, unary calls, queue                           | Real-time chunk streaming with typed Protobuf contract directly to model encoder                                                                                                                                                             |
| 7   | Model worker                                         | Separate Python service                                                                                           | In-process in the API                                   | Models are PyTorch or ONNX and need the GPU                                                                                                                                                                                                  |
| 8   | Authentication & Security                            | OAuth2 with JWT, TLS 1.3                                                                                          | Self-built non-standard auth, basic auth                | Industry standard, robust token lifecycle, matches requirements                                                                                                                                                                              |
| 9   | Cloud data                                           | Accounts, settings, favorites, emergency config                                                                   | Minimal-only, full cloud history                        | Restore a user's setup on a new phone without storing conversations in the cloud                                                                                                                                                             |
| 10  | Client API                                           | Streaming Protobuf (gRPC) for translation (`TranslateChunkRequest` signal-only); REST (OpenAPI) for accounts/sync | Unary REST for translation, JSON everywhere             | Minimizes latency during live signing while keeping CRUD and account endpoints simple and debuggable; translation inference relies exclusively on sensor signals without context hints                                                       |
| 11  | Sync                                                 | Local-first via PowerSync (streaming download/bootstrap) + Spring Boot upload connector with whole-row LWW | Custom push/pull cursor engine, field-level LWW, CRDT   | Avoids hand-written cursor/outbox bugs while keeping whole-row LWW, per-user caps, and Postgres source of truth in Spring Boot                                                                                                               |
| 12  | Repositories                                         | Product monorepo + separate AI repo                                                                               | Single monorepo, polyrepo                               | Atomic contract changes without bloating the repo                                                                                                                                                                                            |
| 13  | Build tool                                           | Gradle + task (Taskfile) + buf (+ uv)                                                                             | Bazel                                                   | Native Android and Spring builds; low setup cost                                                                                                                                                                                             |
| 14  | Data stores                                          | PostgreSQL + S3-compatible storage                                                                                | Postgres only, MongoDB                                  | Relational records, large model files in object storage                                                                                                                                                                                      |
| 15  | Deployment                                           | Docker Compose now, Kubernetes for production                                                                     | Kubernetes only                                         | Simple start, production path kept open                                                                                                                                                                                                      |
| 16  | Text-to-speech                                       | On-device Android TTS + server neural TTS online                                                                  | On-device only, own model                               | Offline for F7, better voice online                                                                                                                                                                                                          |
| 17  | Speech-to-text (F5)                                  | Server model on the worker + Android SpeechRecognizer offline                                                     | Third-party API only                                    | Matches requirements; audio stays in our infrastructure                                                                                                                                                                                      |
| 18  | Model delivery                                       | Object storage + signed manifest                                                                                  | Bundled in APK, Play asset packs                        | Model updates without app releases                                                                                                                                                                                                           |
| 19  | Signal-only inference (elimination of context hints) | Sensor-only inference from synchronized 8-channel sEMG + 6-axis IMU; no context metadata in the contract          | Context hints (location, topics, keywords) fed to model | Eliminates user friction, cognitive load, and model bias; protects privacy by ensuring the translation pipeline requires no location, topic, or phrase metadata                                                                              |
| 20  | On-device runtime                                    | Deferred until benchmarking                                                                                       | LiteRT, ONNX Runtime Mobile, ExecuTorch                 | BiLSTM and CTC conversion must be tested on a low-end phone                                                                                                                                                                                  |
| 21  | Armband hardware                                     | Deferred                                                                                                          | ESP32, nRF52, vendor device                             | Decides BLE throughput for the EMG and IMU streams, and the firmware toolchain                                                                                                                                                               |
| 22  | Right to erasure                                     | Phase 2 `com.sawt.account` (`DELETE /api/v1/users/me`, `POST /api/v1/auth/cancel-deletion`) with `ErasureStep` SPI | Soft-delete only, manual DB cleanups                    | Fulfills account deletion requirements cleanly as soon as user/contact PII exists in Phase 2                                                                                                                                                 |
| 23  | Backend API Architecture                             | Vertical Slice Architecture (`com.sawt.<slice>`)                                                                  | Traditional Layered Architecture (Controllers/Services/Repositories) | Maximizes feature cohesion, eliminates cross-layer file sprawl, keeps changes localized to single slices, and fits incremental phase-by-phase delivery. |
