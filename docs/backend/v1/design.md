# Backend V1: Design, Package Structure, and ERD (Phase 1)

This document is the structural reference for Sawt's Phase 1 (`V1`) Spring Boot backend (`apps/api`): Vertical Slice package layout, endpoint-to-slice index, Flyway migrations (`V1`–`V9`), and the Phase 1 relational ERD and index specification.

- **Architecture & security decisions, rationale, and flow diagrams (`§1`–`§10`):** [decisions-and-flows.md](decisions-and-flows.md)
- **Visual design & ERD:** [diagrams.excalidraw](diagrams.excalidraw)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation & verification tracker:** [checklist.md](checklist.md)

## Contents

- [1. Package Layout (`com.sawt`)](#1-package-layout-comsawt)
- [2. API Endpoints by Slice](#2-api-endpoints-by-slice)
- [3. Relational ERD & Flyway Migrations (`V1`–`V8`)](#3-relational-erd--flyway-migrations-v1v8)
  - [3.1 Flyway Migrations](#31-flyway-migrations)
  - [3.2 Phase 1 Entity-Relationship Diagram](#32-phase-1-entity-relationship-diagram)
  - [3.3 Detailed Constraints & Indexes Specification](#33-detailed-constraints--indexes-specification)
  - [3.4 Structural Schema Notes](#34-structural-schema-notes)

---

## 1. Package Layout (`com.sawt`)

The backend (`apps/api`) follows **Vertical Slice Architecture** (for rationale, encapsulation rules, and trade-offs, see [decisions-and-flows.md §1](decisions-and-flows.md#1-vertical-slice-architecture)):

```plain
com.sawt/
├── common/                             # Cross-cutting shared infrastructure
│   ├── config/                         # JpaConfig, SchedulingConfig, DevDatabaseSeeder
│   ├── security/                       # SecurityConfig, RateLimitFilter, JwtService, RequestIdFilter
│   ├── exception/                      # GlobalExceptionHandler (@ControllerAdvice), ApiException, ErrorResponse
│   ├── audit/                          # AuditService, AuditRetentionJob, AuditLog
│   ├── notification/                   # NotificationRequested, OutboxEventListener, OutboxRelay, RabbitTopologyConfig
│   └── mail/                           # MailSender, SmtpMailSender, MailTemplateRenderer, EmailNotificationConsumer
│
├── auth/                               # Vertical Slice: Authentication & Token Lifecycle
│   ├── AuthController.java             # REST endpoints (/api/v1/auth/*)
│   ├── AuthService.java                # Login, signup, logout, password reset orchestration
│   ├── TokenService.java               # Refresh token issuance, rotation, family revocation
│   ├── OneTimeTokenService.java        # Verification & password-reset token lifecycle
│   ├── RefreshToken.java               # Slice-owned JPA entity
│   ├── OneTimeToken.java               # Slice-owned JPA entity
│   ├── RefreshTokenRepository.java     # Package-private Spring Data JPA repository
│   ├── OneTimeTokenRepository.java     # Package-private Spring Data JPA repository
│   └── dto/                            # Slice-specific request/response DTO records
│
└── user/                               # Vertical Slice: User Identity & Onboarding
    ├── UserController.java             # REST endpoints (/api/v1/me, /api/v1/users/me/*)
    ├── UserService.java                # Public slice API for user lookups & device registration
    ├── OnboardingService.java          # 4-step setup state machine
    ├── User.java / UserProfile.java / SetupProgress.java / Device.java
    ├── *Repository.java                # Package-private Spring Data JPA repositories
    └── dto/                            # Slice-specific request/response DTO records
```

---

## 2. API Endpoints by Slice

All Phase 1 endpoints are rooted at `/api/v1`. Full request/response JSON schemas, validation rules, and `ErrorResponse` payloads live in [contracts/openapi.yml](../../../contracts/openapi.yml).

| Method | Endpoint                              | Slice  | Purpose                                      | Status / Decision Ref                                                                 |
| :----- | :------------------------------------ | :----- | :------------------------------------------- | :------------------------------------------------------------------------------------ |
| POST   | `/api/v1/auth/signup`                 | `auth` | Register an account (anti-enumeration)       | Implemented ([§2](decisions-and-flows.md#2-password-hashing-with-argon2id), [§3](decisions-and-flows.md#3-brute-force-protection-rate-limiting-and-anti-enumeration)) |
| POST   | `/api/v1/auth/login`                  | `auth` | Authenticate & issue token pair              | Implemented ([§5](decisions-and-flows.md#5-hybrid-token--session-architecture-stateless-jwt--rotating-refresh-token-families)) |
| POST   | `/api/v1/auth/refresh`                | `auth` | Rotate refresh token (atomic family check)   | Implemented ([§5](decisions-and-flows.md#5-hybrid-token--session-architecture-stateless-jwt--rotating-refresh-token-families)) |
| POST   | `/api/v1/auth/logout`                 | `auth` | Revoke current session or all devices        | Implemented ([§5](decisions-and-flows.md#5-hybrid-token--session-architecture-stateless-jwt--rotating-refresh-token-families)) |
| POST   | `/api/v1/auth/verify-email`           | `auth` | Verify email using 10m one-time token        | Implemented ([§4](decisions-and-flows.md#4-single-use-verification--recovery-tokens-sha-256--row-locking)) |
| POST   | `/api/v1/auth/resend-verification`    | `auth` | Resend verification (anti-enumeration)       | Implemented ([§4](decisions-and-flows.md#4-single-use-verification--recovery-tokens-sha-256--row-locking), [§10](decisions-and-flows.md#10-reliable-notification-delivery-transactional-outbox--rabbitmq)) |
| POST   | `/api/v1/auth/forgot-password`        | `auth` | Request password reset (anti-enumeration)    | Implemented ([§3](decisions-and-flows.md#3-brute-force-protection-rate-limiting-and-anti-enumeration), [§4](decisions-and-flows.md#4-single-use-verification--recovery-tokens-sha-256--row-locking)) |
| POST   | `/api/v1/auth/reset-password`         | `auth` | Reset password, revoke sessions & auto-login | Implemented ([§4](decisions-and-flows.md#4-single-use-verification--recovery-tokens-sha-256--row-locking)) |
| POST   | `/api/v1/auth/google`                 | `auth` | Google OIDC mobile login & auto-provisioning | Implemented ([§11](decisions-and-flows.md#11-mobile-google-oidc-authentication--account-linking)) |
| GET    | `/api/v1/me`                          | `user` | Fetch current user profile & setup progress  | Implemented ([§7](decisions-and-flows.md#7-multi-level-authorization--onboarding-state-machine)) |
| PATCH  | `/api/v1/me`                          | `user` | Update personal profile (name, picture)      | Implemented ([§7](decisions-and-flows.md#7-multi-level-authorization--onboarding-state-machine)) |
| PATCH  | `/api/v1/users/me/onboarding-profile` | `user` | Set/update Arabic, sign, and UI languages    | Implemented ([§7](decisions-and-flows.md#7-multi-level-authorization--onboarding-state-machine)) |
| PATCH  | `/api/v1/users/me/setup-status`       | `user` | Advance onboarding step (sequential check)   | Implemented ([§7](decisions-and-flows.md#7-multi-level-authorization--onboarding-state-machine)) |

---

## 3. Relational ERD & Flyway Migrations (`V1`–`V9`)

Flyway migrations under `apps/api/src/main/resources/db/migration/` are the single source of truth for the database schema.

### 3.1 Flyway Migrations

| Version | Migration File | Table Created | Purpose |
| :------ | :------------- | :------------ | :------ |
| `V1` | [V1__create_users_table.sql](../../../apps/api/src/main/resources/db/migration/V1__create_users_table.sql) | `users` | Core auth identity, Argon2id password hash, email verification, `google_sub` |
| `V2` | [V2__create_user_profiles_table.sql](../../../apps/api/src/main/resources/db/migration/V2__create_user_profiles_table.sql) | `user_profiles` | User name, avatar URL, and Arabic/sign/interface language preferences |
| `V3` | [V3__create_devices_table.sql](../../../apps/api/src/main/resources/db/migration/V3__create_devices_table.sql) | `devices` | Registered client devices (`device_id`, `platform`, `push_token`, `last_seen_at`) |
| `V4` | [V4__create_refresh_tokens_table.sql](../../../apps/api/src/main/resources/db/migration/V4__create_refresh_tokens_table.sql) | `refresh_tokens` | Hashed opaque refresh tokens, `family_id`, `replaced_by_id`, revocation |
| `V5` | [V5__create_one_time_tokens_table.sql](../../../apps/api/src/main/resources/db/migration/V5__create_one_time_tokens_table.sql) | `one_time_tokens` | Hashed 10-minute single-use email-verification and password-reset tokens |
| `V6` | [V6__create_setup_progress_table.sql](../../../apps/api/src/main/resources/db/migration/V6__create_setup_progress_table.sql) | `setup_progress` | Sequential 4-step onboarding state (`CONNECTION` → `PHONE_COMPATIBILITY`) |
| `V7` | [V7__create_audit_log_table.sql](../../../apps/api/src/main/resources/db/migration/V7__create_audit_log_table.sql) | `audit_log` | Security audit events with `ip_address`, `user_agent`, and JSONB `metadata` |
| `V8` | [V8__create_event_outbox_table.sql](../../../apps/api/src/main/resources/db/migration/V8__create_event_outbox_table.sql) | `event_outbox` | Transactional outbox rows (`PENDING`/`SENT`/`DEAD`) for RabbitMQ relay |
| `V9` | [V9__create_processed_email_events_table.sql](../../../apps/api/src/main/resources/db/migration/V9__create_processed_email_events_table.sql) | `processed_email_events` | Consumer deduplication table for idempotent email delivery across API instances |

### 3.2 Phase 1 Entity-Relationship Diagram

```mermaid
erDiagram
    users ||--|| user_profiles : "has (1:1)"
    users ||--o{ devices : "owns (1:N)"
    users ||--o{ refresh_tokens : "has (1:N)"
    users ||--o{ one_time_tokens : "has (1:N)"
    users ||--|| setup_progress : "has (1:1)"
    users ||--o{ audit_log : "triggers (1:N)"
    devices ||--o{ refresh_tokens : "issued to (1:N)"

    users {
        uuid id PK "Primary Key"
        varchar email UK "UQ: uq_users_email"
        varchar password_hash "Argon2id, NULL for Google-only"
        varchar google_sub UK "PARTIAL UQ IDX: idx_users_google_sub"
        boolean email_verified "Login requirement"
        timestamptz email_verified_at "Verification timestamp"
        timestamptz created_at "Audit timestamp"
        timestamptz updated_at "Audit timestamp"
    }

    user_profiles {
        uuid user_id PK, FK "PK, FK -> users.id (1:1)"
        varchar first_name "Required name"
        varchar last_name "Required surname"
        varchar picture_url "Default name-avatar URL"
        varchar arabic_audio_language "ar-EG, NULL until set"
        varchar sign_language_dialect "egyptian, NULL until set"
        varchar interface_language "ar or en, NULL until set"
        timestamptz updated_at "Update timestamp"
    }

    devices {
        uuid id PK "Primary Key"
        uuid user_id FK "FK, IDX: idx_devices_user_id"
        uuid device_id "COMPOSITE UQ: uq_devices_user_device"
        varchar platform "android or ios"
        varchar name "Model label"
        varchar push_token "Optional push token (reserved)"
        timestamptz last_seen_at "Activity timestamp"
        timestamptz created_at "Registration timestamp"
    }

    refresh_tokens {
        uuid id PK "Primary Key"
        uuid user_id FK "FK, IDX: idx_refresh_tokens_user_id"
        uuid device_id FK "FK, IDX: idx_refresh_tokens_device_id"
        varchar token_hash UK "UQ: uq_refresh_tokens_hash"
        uuid family_id "IDX: idx_refresh_tokens_family_id"
        uuid replaced_by_id FK "Self FK -> refresh_tokens.id"
        timestamptz issued_at "Issue timestamp"
        timestamptz expires_at "IDX: idx_refresh_tokens_expires_at"
        timestamptz revoked_at "Revocation timestamp"
    }

    one_time_tokens {
        uuid id PK "Primary Key"
        uuid user_id FK "COMPOSITE IDX: idx_one_time_tokens_user_type"
        varchar type "COMPOSITE IDX: idx_one_time_tokens_user_type"
        varchar token_hash UK "UQ: uq_one_time_tokens_hash"
        timestamptz expires_at "created_at + 10 min TTL"
        timestamptz used_at "NULL until consumed"
        timestamptz created_at "Issue timestamp"
    }

    setup_progress {
        uuid user_id PK, FK "PK, FK -> users.id (1:1)"
        varchar current_step "CONNECTION..PHONE_COMPATIBILITY"
        timestamptz connection_completed_at "Step 1 timestamp"
        timestamptz calibration_completed_at "Step 2 timestamp"
        timestamptz emergency_setup_completed_at "Step 3 timestamp"
        timestamptz phone_compatibility_completed_at "Step 4 timestamp"
        timestamptz updated_at "Transition timestamp"
    }

    audit_log {
        bigint id PK "Bigserial Primary Key"
        uuid user_id FK "COMPOSITE IDX: idx_audit_log_user_created"
        varchar event_type "IDX: idx_audit_log_event_type"
        varchar ip_address "Client IP"
        varchar user_agent "Client agent"
        jsonb metadata "Context JSON"
        timestamptz created_at "COMPOSITE IDX: idx_audit_log_user_created"
    }

    event_outbox {
        uuid id PK "Event id (also consumer dedupe key)"
        varchar event_type "e.g. NotificationRequested"
        varchar routing_key "RabbitMQ routing key, e.g. email.email_verification"
        text payload "JSON event body (nulled once SENT)"
        varchar status "PENDING, SENT, DEAD. COMPOSITE IDX: idx_event_outbox_status_next"
        int attempts "Relay attempt count"
        timestamptz next_attempt_at "Backoff schedule. COMPOSITE IDX: idx_event_outbox_status_next"
        text last_error "Last relay failure"
        timestamptz created_at "Audit timestamp"
        timestamptz sent_at "Set when confirmed by broker"
    }

    processed_email_events {
        uuid event_id PK "Event id (idempotent consumer key)"
        timestamptz processed_at "IDX: idx_processed_email_events_processed_at"
    }
```

### 3.3 Detailed Constraints & Indexes Specification

| Table                 | Index / Constraint Name         | Type              | Column(s)                    | Condition / Details                      | Purpose                                                        |
| :-------------------- | :------------------------------ | :---------------- | :--------------------------- | :--------------------------------------- | :------------------------------------------------------------- |
| **`users`**           | `pk_users`                      | Primary Key       | `id`                         | B-tree                                   | Unique identity identifier                                     |
|                       | `uq_users_email`                | Unique Constraint | `email`                      | B-tree                                   | Prevents duplicate user registrations                          |
|                       | `idx_users_google_sub`          | Unique Index      | `google_sub`                 | Partial: `WHERE google_sub IS NOT NULL`  | Fast Google OAuth login & duplicate Google account prevention  |
| **`user_profiles`**   | `pk_user_profiles`              | Primary Key & FK  | `user_id`                    | References `users(id)` ON DELETE CASCADE | Enforces strict 1:1 relationship with `users`                  |
| **`devices`**         | `pk_devices`                    | Primary Key       | `id`                         | B-tree                                   | Unique device record identifier                                |
|                       | `uq_devices_user_device`        | Unique Constraint | `(user_id, device_id)`       | B-tree                                   | One unique physical device per user account                    |
|                       | `idx_devices_user_id`           | Index             | `user_id`                    | B-tree                                   | Fast lookup of all devices owned by a user                     |
| **`refresh_tokens`**  | `pk_refresh_tokens`             | Primary Key       | `id`                         | B-tree                                   | Unique token row identifier                                    |
|                       | `uq_refresh_tokens_hash`        | Unique Constraint | `token_hash`                 | B-tree (SHA-256)                         | Fast authentication lookup by presented token                  |
|                       | `idx_refresh_tokens_user_id`    | Index             | `user_id`                    | B-tree                                   | Fast lookup for "logout all devices" / account deletion        |
|                       | `idx_refresh_tokens_device_id`  | Index             | `device_id`                  | B-tree                                   | Lookup sessions belonging to a specific device                 |
|                       | `idx_refresh_tokens_family_id`  | Index             | `family_id`                  | B-tree                                   | Rapid revocation of entire token family upon reuse detection   |
|                       | `idx_refresh_tokens_expires_at` | Index             | `expires_at`                 | B-tree                                   | Background cleanup jobs purging expired tokens                 |
| **`one_time_tokens`** | `pk_one_time_tokens`            | Primary Key       | `id`                         | B-tree                                   | Unique token row identifier                                    |
|                       | `uq_one_time_tokens_hash`       | Unique Constraint | `token_hash`                 | B-tree (SHA-256)                         | Fast token lookup upon email verification / password reset     |
|                       | `idx_one_time_tokens_user_type` | Composite Index   | `(user_id, type)`            | B-tree                                   | Invalidation of prior active tokens when user re-requests link |
| **`setup_progress`**  | `pk_setup_progress`             | Primary Key & FK  | `user_id`                    | References `users(id)` ON DELETE CASCADE | Enforces strict 1:1 relationship with `users`                  |
| **`audit_log`**       | `pk_audit_log`                  | Primary Key       | `id`                         | Bigserial B-tree                         | Unique sequential log entry identifier                         |
|                       | `idx_audit_log_user_created`    | Composite Index   | `(user_id, created_at DESC)` | B-tree                                   | Fast chronological retrieval of user activity history          |
|                       | `idx_audit_log_event_type`      | Index             | `event_type`                 | B-tree                                   | Security monitoring & metric queries (e.g. failed logins)      |
| **`event_outbox`**    | `pk_event_outbox`               | Primary Key       | `id`                         | UUID B-tree                              | Unique event identifier (also consumer dedupe key)             |
|                       | `idx_event_outbox_status_next`  | Composite Index   | `(status, next_attempt_at)`  | B-tree                                   | Fast polling of due `PENDING` outbox rows (`SKIP LOCKED`)      |
| **`processed_email_events`** | `pk_processed_email_events` | Primary Key     | `event_id`                   | UUID B-tree                              | Prevents duplicate email delivery on RabbitMQ redelivery       |
|                       | `idx_processed_email_events_processed_at` | Index | `processed_at`             | B-tree                                   | Cleanup of aged deduplication rows                             |

### 3.4 Structural Schema Notes

- **Identity vs. Profile Separation:** `users` holds authentication state only (`email`, `password_hash`, `google_sub`, `email_verified`). Personal attributes and the 3-part language configuration live in `user_profiles` (1:1 via shared PK `user_id`), initialized at signup with a default avatar URL (`https://ui-avatars.com/api/?name={firstName}+{lastName}`).
- **Cascade Behaviour:** `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, and `setup_progress` use `ON DELETE CASCADE` referencing `users(id)`. `audit_log.user_id` uses `ON DELETE SET NULL` (see [decisions-and-flows.md §9](decisions-and-flows.md#9-dual-transaction-security-auditing-pii-masking--retention)).
- **Token Digest Storage:** Both `refresh_tokens.token_hash` and `one_time_tokens.token_hash` store 64-character hex SHA-256 digests, never raw bearer values (see [decisions-and-flows.md §4](decisions-and-flows.md#4-single-use-verification--recovery-tokens-sha-256--row-locking) & [§5](decisions-and-flows.md#5-hybrid-token--session-architecture-stateless-jwt--rotating-refresh-token-families)).
