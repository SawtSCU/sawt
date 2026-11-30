# Backend V2: Design, Endpoints, and ERD (Phase 2)

This document is the unified structural reference for Phase 2 (`com.sawt.sync`, `com.sawt.account`): endpoint-to-slice index, PowerSync integration, Flyway migrations (`V10`–`V18`), and the full PostgreSQL ERD after Phase 2.

- **Techniques, decisions, and workflows:** [decisions-and-flows.md](decisions-and-flows.md)
- **Visual design & ERD:** [v2-design.excalidraw](v2-design.excalidraw)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation tracking:** [checklist.md](checklist.md)
- **Phase 1 baseline:** [v1/design.md](../v1/design.md)

## Contents

- [Backend V2: Design, Endpoints, and ERD (Phase 2)](#backend-v2-design-endpoints-and-erd-phase-2)
  - [Contents](#contents)
  - [1. API endpoints by slice](#1-api-endpoints-by-slice)
  - [2. Migrations (`V10`–`V18`)](#2-migrations-v10v18)
  - [3. Full schema (Phase 1 + Phase 2)](#3-full-schema-phase-1--phase-2)
  - [4. Detailed Constraints \& Indexes Specification (Phase 2 additions)](#4-detailed-constraints--indexes-specification-phase-2-additions)
    - [Synced tables: shared index pattern](#synced-tables-shared-index-pattern)
    - [Table-specific constraints](#table-specific-constraints)
  - [5. PowerSync Sync Rules & Schema Notes](#5-powersync-sync-rules--schema-notes)

## 1. API endpoints by slice

REST request/response shapes must be maintained in [contracts/openapi.yml](../../../contracts/openapi.yml). Downloads, streaming updates, and new-device bootstrap are handled directly by **PowerSync** rather than custom `/pull` endpoints.

| Method | Path                       | Slice     | Auth   | Success | Errors                                                                                 |
| :----- | :------------------------- | :-------- | :----- | :------ | :------------------------------------------------------------------------------------- |
| POST   | `/api/v1/sync/upload`      | `sync`    | JWT    | `200`   | `400` validation, `401`, `403` foreign device/row, `404` entity, `413`, `422` limit, `429` |
| GET    | `/.well-known/jwks.json`   | `auth`    | Public | `200`   | — (public keys for PowerSync JWT verification)                                         |
| GET    | `/api/v1/me/export`          | `account` | JWT    | `200`   | `401`, `429` *(Postponed from Phase 2)*                                                        |
| DELETE | `/api/v1/users/me`           | `account` | JWT    | `202`   | `401` wrong/missing password, `409` deletion already pending, `429`                            |
| POST   | `/api/v1/auth/cancel-deletion` | `account` | Public | `200`   | `401` invalid credentials, `409` account not pending deletion, `429`                           |

Error bodies use the V1 `ErrorResponse` envelope. New codes: `SYNC_ENTITY_NOT_FOUND`, `SYNC_BATCH_TOO_LARGE`, `SYNC_LIMIT_EXCEEDED`, `ACCOUNT_PENDING_DELETION`.

> Path note: the roadmap fixes `/api/v1/me/export` (under `/me`) and `DELETE /api/v1/users/me` (under `/users/me`). They are inconsistent with each other but are kept as written in the roadmap and V1's `/me` + `/users/me/*` precedent.

## 2. Migrations (`V10`–`V18`)

Phase 1 used `V1`–`V9` (including `V9__create_processed_email_events_table.sql`). Phase 2 continues the Flyway numbering (the roadmap's "`V2`" is the phase label, not the migration number). Migrations are the source of truth once they exist.

| Migration | File                                       | Contents                                                            |
| :-------- | :----------------------------------------- | :------------------------------------------------------------------ |
| `V10`     | `V10__create_phrase_groups_table.sql`      | `phrase_groups` + indexes                                           |
| `V11`     | `V11__create_favorite_phrases_table.sql`   | `favorite_phrases` + indexes                                        |
| `V12`     | `V12__create_user_settings_table.sql`      | `user_settings` + indexes                                           |
| `V13`     | `V13__create_emergency_config_table.sql`   | `emergency_config` + indexes                                        |
| `V14`     | `V14__create_emergency_contacts_table.sql` | `emergency_contacts` + indexes                                      |
| `V15`     | `V15__create_powersync_publication.sql`    | `powersync` PostgreSQL logical replication publication              |
| `V16`     | `V16__add_deletion_status_to_users.sql`    | `users.status` (`ACTIVE`/`PENDING_DELETION`), `delete_after` + idx  |
| `V17`     | `V17__create_erasure_requests_table.sql`   | `erasure_requests` deletion ledger + indexes                        |
| `V18`     | `V18__add_user_id_to_event_outbox.sql`     | nullable `event_outbox.user_id` + partial index (erasure cleanup)   |

> **Postponed:** `calibration_hints` (per-armband sEMG gain/offset normalization) is deferred from Phase 2 and will be added in a later migration when armband calibration sync is scheduled.

## 3. Full schema (Phase 1 + Phase 2)

```mermaid
erDiagram
    users ||--|| user_profiles : "has (1:1)"
    users ||--o{ devices : "owns (1:N)"
    users ||--o{ refresh_tokens : "has (1:N)"
    users ||--o{ one_time_tokens : "has (1:N)"
    users ||--|| setup_progress : "has (1:1)"
    users ||--o{ audit_log : "triggers (1:N)"
    devices ||--o{ refresh_tokens : "issued to (1:N)"
    users ||--o{ phrase_groups : "owns (1:N)"
    users ||--o{ favorite_phrases : "owns (1:N)"
    users ||--|| user_settings : "has (1:1)"
    users ||--|| emergency_config : "has (1:1)"
    users ||--o{ emergency_contacts : "owns (1:N)"
    phrase_groups ||--o{ favorite_phrases : "groups (soft ref, no FK)"
    users ||--o{ event_outbox : "targets (soft ref, no FK)"
    users ||..o{ erasure_requests : "erased by (soft ref, no FK)"

    users {
        uuid id PK "Primary Key"
        varchar email UK "UQ: uq_users_email"
        varchar password_hash "Argon2id, NULL for Google-only"
        varchar google_sub UK "PARTIAL UQ IDX: idx_users_google_sub"
        boolean email_verified "Login requirement"
        timestamptz email_verified_at "Verification timestamp"
        varchar status "NEW V16: ACTIVE or PENDING_DELETION"
        timestamptz delete_after "NEW V16: grace period deadline (now + 30d), NULL when ACTIVE"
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
        varchar push_token "FCM token for Phase 6"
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
        uuid user_id "NEW V18: nullable soft ref, PARTIAL IDX: idx_event_outbox_user_id"
        varchar event_type "e.g. NotificationRequested"
        varchar routing_key "RabbitMQ routing key"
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

    phrase_groups {
        uuid id PK "Client-generated UUIDv4 (PowerSync PK)"
        uuid user_id FK "FK -> users.id CASCADE, IDX: idx_phrase_groups_user_id"
        varchar name "Group label e.g. Doctor, max 80"
        int sort_order "Display order"
        timestamptz client_updated_at "LWW clock (client)"
        timestamptz deleted_at "Tombstone marker, NULL = live"
        uuid last_modified_device_id "Writer device, LWW tie-break"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    favorite_phrases {
        uuid id PK "Client-generated UUIDv4 (PowerSync PK)"
        uuid user_id FK "FK -> users.id CASCADE, IDX: idx_favorite_phrases_user_id"
        uuid group_id "Soft ref -> phrase_groups.id, NULL = ungrouped"
        varchar text "Phrase, max 500"
        boolean quick_call "F11 quick in-call phrase flag"
        int sort_order "Display order"
        timestamptz client_updated_at "LWW clock (client)"
        timestamptz deleted_at "Tombstone marker, NULL = live"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    user_settings {
        uuid id PK "Singleton PK: CHECK (id = user_id)"
        uuid user_id FK "FK -> users.id CASCADE, IDX: idx_user_settings_user_id"
        boolean history_recording_enabled "F6 history toggle"
        varchar storage_mode "TRANSLATED_ONLY or FULL_DIALOGUE"
        boolean haptics_enabled "Vibration feedback"
        jsonb preferences "Extensible prefs, max 4 KB"
        timestamptz client_updated_at "LWW clock (client)"
        timestamptz deleted_at "Tombstone marker (reset)"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    emergency_config {
        uuid id PK "Singleton PK: CHECK (id = user_id)"
        uuid user_id FK "FK -> users.id CASCADE, IDX: idx_emergency_config_user_id"
        varchar message_text "Distress message, max 500"
        boolean sms_enabled "Send SMS to contacts"
        boolean gps_enabled "Include location link"
        smallint countdown_seconds "Cancel countdown 3..30"
        boolean gesture_enabled "Armband gesture trigger"
        timestamptz client_updated_at "LWW clock (client)"
        timestamptz deleted_at "Tombstone marker (reset)"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    emergency_contacts {
        uuid id PK "Client-generated UUIDv4 (PowerSync PK)"
        uuid user_id FK "FK -> users.id CASCADE, IDX: idx_emergency_contacts_user_id"
        varchar name "Contact display name, NULL on tombstone"
        varchar phone "Phone number, NULL on tombstone"
        int priority "Notify order"
        timestamptz client_updated_at "LWW clock (client)"
        timestamptz deleted_at "Tombstone, name/phone nulled immediately"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    erasure_requests {
        uuid id PK "Primary Key"
        uuid user_ref "Erased user id, NO FK (must outlive user; deletion ledger)"
        varchar requested_by "USER or ADMIN"
        varchar status "SCHEDULED, CANCELLED, IN_PROGRESS, COMPLETED, FAILED"
        timestamptz delete_after "End of 30-day grace period"
        jsonb steps "Per-step result e.g. outbox, session, s3 (Phase 5), postgres"
        text failure_reason "Set on FAILED"
        timestamptz requested_at "Request timestamp"
        timestamptz completed_at "Completion timestamp"
    }
```

## 4. Detailed Constraints & Indexes Specification (Phase 2 additions)

All Phase 1 constraints and indexes are unchanged; see [v1/design.md](../v1/design.md#detailed-constraints--indexes-specification) (one addition to `event_outbox` below).

### Synced tables: shared index pattern

Every synced table (`phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts`) gets the same core constraints/indexes. `<t>` is the table name.

| Index / Constraint | Type        | Column(s)                | Condition / Details | Purpose                                                                                                                               |
| :----------------- | :---------- | :----------------------- | :------------------ | :------------------------------------------------------------------------------------------------------------------------------------ |
| `pk_<t>`           | Primary Key | `id`                     | UUID B-tree         | Single-column PK required by PowerSync; serves upload connector LWW lookups by `id`                                                   |
| `fk_<t>_user`      | Foreign Key | `user_id` -> `users(id)` | `ON DELETE CASCADE` | Account erasure removes every synced row (live + tombstones) atomically                                                               |
| `idx_<t>_user_id`  | Index       | `user_id`                | B-tree              | Serves PowerSync Sync Rules (`WHERE user_id = ...`), GDPR export, per-user live cap counts, and `ON DELETE CASCADE` without table scans |

Why these and nothing more:

- **Upload connector** looks up rows by `pk_<t>` (`id`) and verifies `row.user_id == jwtUserId` in application code.
- **PowerSync Sync Rules**, **GDPR export**, **per-user cap checks**, and **cascade erasure** all query by `user_id` via `idx_<t>_user_id`.
- **No `server_seq` column or cursor index:** PowerSync handles incremental replication and client checkpoints via PostgreSQL WAL.
- **No tombstone purge index:** Tombstones are kept indefinitely for delete-vs-edit LWW safety (and purged on account erasure via `ON DELETE CASCADE`).
- **No index on `client_updated_at`:** LWW compares it in memory against the row already fetched by `pk_<t>`.

### Table-specific constraints

| Table                    | Constraint / Index              | Type          | Column(s)                 | Condition / Details                                                                                                              | Purpose                                                                           |
| :----------------------- | :------------------------------ | :------------ | :------------------------ | :------------------------------------------------------------------------------------------------------------------------------- | :-------------------------------------------------------------------------------- |
| **`phrase_groups`**      | `ck_phrase_groups_name`         | Check         | `name`                    | `length(name) BETWEEN 1 AND 80`                                                                                                  | Input bound                                                                       |
| **`favorite_phrases`**   | `idx_favorite_phrases_group`    | Index         | `(user_id, group_id)`     | Partial: `WHERE group_id IS NOT NULL`                                                                                            | Export grouping and optional server-side filtering. No FK (see notes)             |
|                          | `ck_favorite_phrases_text`      | Check         | `text`                    | `length(text) BETWEEN 1 AND 500`                                                                                                 | Input bound                                                                       |
| **`user_settings`**      | `ck_user_settings_singleton`    | Check         | `id, user_id`             | `id = user_id`                                                                                                                   | At most one settings row per user, deterministic offline across devices           |
|                          | `ck_user_settings_storage_mode` | Check         | `storage_mode`            | `IN ('TRANSLATED_ONLY','FULL_DIALOGUE')`                                                                                         | Closed value set                                                                  |
|                          | `ck_user_settings_prefs_size`   | Check         | `preferences`             | `pg_column_size(preferences) <= 4096`                                                                                            | Bound the free-form blob                                                          |
| **`emergency_config`**   | `ck_emergency_config_singleton` | Check         | `id, user_id`             | `id = user_id`                                                                                                                   | Same singleton rule                                                               |
|                          | `ck_emergency_config_countdown` | Check         | `countdown_seconds`       | `BETWEEN 3 AND 30`                                                                                                               | Matches F7 cancel countdown                                                       |
| **`emergency_contacts`** | `ck_emergency_contacts_live`    | Check         | `name, phone, deleted_at` | `(deleted_at IS NULL AND name IS NOT NULL AND phone IS NOT NULL) OR (deleted_at IS NOT NULL AND name IS NULL AND phone IS NULL)` | Live rows must carry name and phone; tombstones carry none (zero PII retained)    |
| **`users`** (V16)        | `ck_users_status`               | Check         | `status`                  | `IN ('ACTIVE','PENDING_DELETION')`                                                                                               | Closed lifecycle state set                                                        |
|                          | `ck_users_delete_after`         | Check         | `status, delete_after`    | `(status = 'ACTIVE' AND delete_after IS NULL) OR (status = 'PENDING_DELETION' AND delete_after IS NOT NULL)`                     | Enforces grace-period deadline iff pending deletion                               |
|                          | `idx_users_pending_deletion`    | Partial Index | `delete_after`            | `WHERE status = 'PENDING_DELETION'`                                                                                              | Fast batched selection of due accounts by `AccountErasurePurgeJob`                |
| **`erasure_requests`** (V17) | `pk_erasure_requests`       | Primary Key   | `id`                      | UUID B-tree                                                                                                                      | Unique request identifier                                                         |
|                          | `idx_erasure_requests_user_ref` | Index         | `user_ref`                | B-tree                                                                                                                           | Look up deletion ledger entries (GDPR proof & post-restore replay)                |
|                          | `uq_erasure_requests_active`    | Unique Index  | `user_ref`                | Partial: `WHERE status IN ('SCHEDULED','IN_PROGRESS')`                                                                           | Prevents concurrent duplicate erasure requests (`409 Conflict`)                   |
|                          | `idx_erasure_requests_status`   | Partial Index | `(status, requested_at)`  | `WHERE status IN ('SCHEDULED','IN_PROGRESS','FAILED')`                                                                           | Find due, stuck, or failed erasures for scheduled purge / retry / alerting        |
|                          | `ck_erasure_requests_status`    | Check         | `status`                  | `IN ('SCHEDULED','CANCELLED','IN_PROGRESS','COMPLETED','FAILED')`                                                                | Closed value set                                                                  |
|                          | `ck_erasure_requests_actor`     | Check         | `requested_by`            | `IN ('USER','ADMIN')`                                                                                                            | Records whether owner or admin initiated deletion                                 |
| **`event_outbox`** (V18) | `idx_event_outbox_user_id`      | Partial Index | `user_id`                 | `WHERE user_id IS NOT NULL AND status = 'PENDING'`                                                                               | Erasure cancels a user's still-pending notification emails                        |

## 5. PowerSync Sync Rules & Schema Notes

```yaml
bucket_definitions:
  user_data:
    parameters: SELECT request.user_id() AS user_id
    data:
      - SELECT * FROM phrase_groups WHERE user_id = bucket.user_id AND deleted_at IS NULL
      - SELECT * FROM favorite_phrases WHERE user_id = bucket.user_id AND deleted_at IS NULL
      - SELECT * FROM user_settings WHERE user_id = bucket.user_id AND deleted_at IS NULL
      - SELECT * FROM emergency_config WHERE user_id = bucket.user_id AND deleted_at IS NULL
      - SELECT * FROM emergency_contacts WHERE user_id = bucket.user_id AND deleted_at IS NULL
```

- **Single-column PK & tenancy.** Every synced table uses `id UUID PRIMARY KEY` (required by PowerSync) with `user_id` indexed and enforced on every upload (`row.user_id == jwtUserId`; cross-user collisions return `403 Forbidden`). `user_id` is always taken from the verified JWT `sub`, never from the request body.
- **Singleton tables.** `user_settings` and `emergency_config` enforce `CHECK (id = user_id)` so concurrent offline creation on two devices always converges on the same globally unique row.
- **No FK from `favorite_phrases.group_id` to `phrase_groups`.** Offline devices may upload in arbitrary order and a group may be tombstoned while favorites still point at it. A hard FK would reject valid uploads. The client treats a missing or deleted group as "ungrouped".
- **Tombstones & indefinite retention.** A delete sets `deleted_at = server_now` and updates `client_updated_at`. PowerSync's `AND deleted_at IS NULL` Sync Rule removes the row from all client devices automatically, while PostgreSQL retains the tombstone indefinitely to block stale offline edits from resurrecting deleted rows. `emergency_contacts` immediately nulls `name` and `phone` (`ck_emergency_contacts_live`). A later write with a strictly newer `client_updated_at` resurrects a tombstoned row (clears `deleted_at`).
- **`emergency_contacts` storage.** Stored as standard `VARCHAR` columns protected by TLS in transit and database disk encryption at rest (matching `users` and `user_profiles`), with `ck_emergency_contacts_live` guaranteeing that tombstoned contacts retain zero PII.
- **`users` email uniqueness during grace period (V16).** `uq_users_email` remains active while a user is `PENDING_DELETION` so nobody else can register the email and collide with the login-to-cancel flow during the 30-day window. Once `AccountErasurePurgeJob` hard-deletes the `users` row, the email is freed automatically.
- **`erasure_requests` has no FK to `users` (V17).** The record must outlive the deleted user. It stores only an opaque `user_ref` UUID, `requested_by`, `status`, and timestamps—zero PII (no email, name, or IP). Completed rows serve as Sawt's **deletion ledger** (both GDPR proof and a replay list after any database backup restore so erased users are never resurrected).
- **`audit_log.user_id` is `ON DELETE SET NULL`** (V1). Erasure therefore leaves anonymized audit rows until the 90-day retention purge. An `ACCOUNT_ERASED` event is written with `user_id` NULL and `metadata.erasure_request_id`.
- **`event_outbox.user_id`** (V18, nullable, no FK) lets erasure cancel `PENDING` rows that would still email the deleted user and null their payloads. Existing rows keep `NULL`; V1 event publishers must populate `NotificationRequested.userId` going forward.
- **Cascade coverage.** Every user-owned table references `users(id)` with `ON DELETE CASCADE`. Deleting the `users` row removes `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, and all five synced tables (both live rows and tombstones). Phase 5 adds its tables and S3/R2 prefixes as extra erasure steps; the `steps` JSON in `erasure_requests` is designed to record them.
