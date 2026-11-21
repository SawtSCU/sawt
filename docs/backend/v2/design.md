# Backend V2: Design, Endpoints, and ERD (Phase 2)

This document is the unified structural reference for Phase 2 (`com.sawt.sync`, `com.sawt.account`): endpoint-to-slice index, Flyway migrations (`V9`–`V16`), and the full PostgreSQL ERD after Phase 2.

- **Techniques, decisions (`D1`–`D12`), and workflows:** [decisions-and-flows.md](decisions-and-flows.md)
- **Visual design & ERD:** [v2-design.excalidraw](v2-design.excalidraw)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation tracking:** [checklist.md](checklist.md)
- **Phase 1 baseline:** [v1/design.md](../v1/design.md)

## Contents

- [Backend V2: Design, Endpoints, and ERD (Phase 2)](#backend-v2-design-endpoints-and-erd-phase-2)
  - [Contents](#contents)
  - [1. API endpoints by slice](#1-api-endpoints-by-slice)
  - [2. Migrations (`V9`–`V16`)](#2-migrations-v9v16)
  - [3. Full schema (Phase 1 + Phase 2)](#3-full-schema-phase-1--phase-2)
  - [4. Detailed Constraints \& Indexes Specification (Phase 2 additions)](#4-detailed-constraints--indexes-specification-phase-2-additions)
    - [Sequence](#sequence)
    - [Synced tables: shared index pattern](#synced-tables-shared-index-pattern)
    - [Table-specific constraints](#table-specific-constraints)
  - [5. Schema notes](#5-schema-notes)

## 1. API endpoints by slice

REST request/response shapes must be maintained in [contracts/openapi.yml](../../../contracts/openapi.yml).

| Method | Path                         | Slice     | Auth | Success | Errors                                                                                 |
| :----- | :--------------------------- | :-------- | :--- | :------ | :------------------------------------------------------------------------------------- |
| POST   | `/api/v1/sync/{entity}/push` | `sync`    | JWT  | `200`   | `400` validation, `401`, `403` foreign device, `404` entity, `413`, `422` limit, `429` |
| GET    | `/api/v1/sync/{entity}/pull` | `sync`    | JWT  | `200`   | `400` bad cursor/limit, `401`, `404` entity, `429`                                     |
| GET    | `/api/v1/me/export`          | `account` | JWT  | `200`   | `401`, `429`                                                                           |
| DELETE | `/api/v1/users/me`           | `account` | JWT  | `204`   | `401` wrong password, `429`, `500` step failure (retryable)                            |

Error bodies use the V1 `ErrorResponse` envelope. New codes: `SYNC_ENTITY_NOT_FOUND`, `SYNC_BATCH_TOO_LARGE`, `SYNC_LIMIT_EXCEEDED`, `SYNC_INVALID_CURSOR`.

> Path note: the roadmap fixes `/api/v1/me/export` (under `/me`) and `DELETE /api/v1/users/me` (under `/users/me`). They are inconsistent with each other but are kept as written in the roadmap and V1's `/me` + `/users/me/*` precedent.

## 2. Migrations (`V9`–`V16`)

Phase 1 used `V1`–`V8`. Phase 2 continues the Flyway numbering (the roadmap's "`V2`" is the phase label, not the migration number). Migrations are the source of truth once they exist.

| Migration | File                                       | Contents                                                          |
| :-------- | :----------------------------------------- | :---------------------------------------------------------------- |
| `V9`      | `V9__create_sync_server_seq.sql`           | `CREATE SEQUENCE sync_server_seq`                                 |
| `V10`     | `V10__create_phrase_groups_table.sql`      | `phrase_groups` + indexes                                         |
| `V11`     | `V11__create_favorite_phrases_table.sql`   | `favorite_phrases` + indexes                                      |
| `V12`     | `V12__create_user_settings_table.sql`      | `user_settings` + indexes                                         |
| `V13`     | `V13__create_emergency_config_table.sql`   | `emergency_config` + indexes                                      |
| `V14`     | `V14__create_emergency_contacts_table.sql` | `emergency_contacts` (encrypted columns) + indexes                |
| `V15`     | `V15__create_erasure_requests_table.sql`   | `erasure_requests` + indexes                                      |
| `V16`     | `V16__add_user_id_to_event_outbox.sql`     | nullable `event_outbox.user_id` + partial index (erasure cleanup) |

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
        uuid user_id "NEW V16: nullable soft ref, PARTIAL IDX: idx_event_outbox_user_id"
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

    phrase_groups {
        uuid user_id PK, FK "COMPOSITE PK (user_id, id), FK -> users.id CASCADE"
        uuid id PK "Client-generated UUID"
        varchar name "Group label e.g. Doctor, max 80"
        int sort_order "Display order"
        timestamptz client_updated_at "LWW clock (client)"
        bigint server_seq UK "UQ(user_id, server_seq) pull cursor"
        timestamptz deleted_at "Tombstone marker, NULL = live"
        uuid last_modified_device_id "Writer device, LWW tie-break"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    favorite_phrases {
        uuid user_id PK, FK "COMPOSITE PK (user_id, id), FK -> users.id CASCADE"
        uuid id PK "Client-generated UUID"
        uuid group_id "Soft ref -> phrase_groups.id, NULL = ungrouped"
        varchar text "Phrase, max 500"
        boolean quick_call "F11 quick in-call phrase flag"
        int sort_order "Display order"
        timestamptz client_updated_at "LWW clock (client)"
        bigint server_seq UK "UQ(user_id, server_seq) pull cursor"
        timestamptz deleted_at "Tombstone marker"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    user_settings {
        uuid user_id PK, FK "COMPOSITE PK (user_id, id), FK -> users.id CASCADE"
        uuid id PK "Fixed singleton UUID, CHECK enforced"
        boolean history_recording_enabled "F6 history toggle"
        varchar storage_mode "TRANSLATED_ONLY or FULL_DIALOGUE"
        boolean haptics_enabled "Vibration feedback"
        jsonb preferences "Extensible prefs, max 4 KB"
        timestamptz client_updated_at "LWW clock (client)"
        bigint server_seq UK "UQ(user_id, server_seq) pull cursor"
        timestamptz deleted_at "Tombstone marker (reset)"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    emergency_config {
        uuid user_id PK, FK "COMPOSITE PK (user_id, id), FK -> users.id CASCADE"
        uuid id PK "Fixed singleton UUID, CHECK enforced"
        varchar message_text "Distress message, max 500"
        boolean sms_enabled "Send SMS to contacts"
        boolean gps_enabled "Include location link"
        smallint countdown_seconds "Cancel countdown 3..30"
        boolean gesture_enabled "Armband gesture trigger"
        timestamptz client_updated_at "LWW clock (client)"
        bigint server_seq UK "UQ(user_id, server_seq) pull cursor"
        timestamptz deleted_at "Tombstone marker (reset)"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    emergency_contacts {
        uuid user_id PK, FK "COMPOSITE PK (user_id, id), FK -> users.id CASCADE"
        uuid id PK "Client-generated UUID"
        bytea name_enc "AES-256-GCM: iv(12) + ciphertext + tag(16)"
        bytea phone_enc "AES-256-GCM: iv(12) + ciphertext + tag(16)"
        smallint enc_key_id "Key version for rotation"
        int priority "Notify order"
        timestamptz client_updated_at "LWW clock (client)"
        bigint server_seq UK "UQ(user_id, server_seq) pull cursor"
        timestamptz deleted_at "Tombstone, ciphertext nulled"
        uuid last_modified_device_id "Writer device"
        timestamptz created_at "Server insert time"
        timestamptz updated_at "Server write time"
    }

    erasure_requests {
        uuid id PK "Primary Key"
        uuid user_ref "Erased user id, NO FK (must outlive user)"
        varchar status "IN_PROGRESS, COMPLETED, FAILED"
        jsonb steps "Per-step result e.g. postgres, s3 (Phase 5)"
        text failure_reason "Set on FAILED"
        timestamptz requested_at "Request timestamp"
        timestamptz completed_at "Completion timestamp"
    }
```

## 4. Detailed Constraints & Indexes Specification (Phase 2 additions)

All Phase 1 constraints and indexes are unchanged; see [v1/design.md](../v1/design.md#detailed-constraints--indexes-specification) (one addition to `event_outbox` below).

### Sequence

| Object            | Details                                                                                                                                   |
| :---------------- | :---------------------------------------------------------------------------------------------------------------------------------------- |
| `sync_server_seq` | `BIGINT`, `START 1 INCREMENT 1 CACHE 1`, no wrap-around. Global, shared by all five synced tables. Each write calls `nextval` explicitly. |

> `CACHE 1` keeps gaps minimal. Gaps are harmless (cursors are `>` comparisons) but contiguity is never assumed.

### Synced tables: shared index pattern

Every synced table (`phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts`) gets the same three indexes. `<t>` is the table name.

| Index / Constraint   | Type          | Column(s)                | Condition / Details            | Purpose                                                                                                              |
| :------------------- | :------------ | :----------------------- | :----------------------------- | :------------------------------------------------------------------------------------------------------------------- |
| `pk_<t>`             | Primary Key   | `(user_id, id)`          | B-tree. `user_id` first        | Per-user record lookup for push upserts. Also serves "all rows of a user" (export, delete) via the leading column    |
| `fk_<t>_user`        | Foreign Key   | `user_id` -> `users(id)` | `ON DELETE CASCADE`            | Account erasure removes every synced row. No separate `user_id` index needed: the PK prefix already covers the FK    |
| `uq_<t>_user_seq`    | Unique Index  | `(user_id, server_seq)`  | B-tree                         | The pull query: `WHERE user_id = ? AND server_seq > ? ORDER BY server_seq LIMIT ?` becomes a single index range scan |
| `idx_<t>_tombstones` | Partial Index | `deleted_at`             | `WHERE deleted_at IS NOT NULL` | Daily tombstone purge job. Stays tiny because live rows are excluded                                                 |

Why these and nothing more:

- **Pull** is the hot path and is fully served by `uq_<t>_user_seq` (equality on `user_id`, range on `server_seq`, already ordered, no sort step).
- **Push** touches rows by full PK `(user_id, id)`: `pk_<t>`.
- **Live-only reads** are not a query pattern. Clients pull tombstones too, so there is no `WHERE deleted_at IS NULL` index.
- **No index on `client_updated_at`.** LWW compares it in memory against the row already fetched by PK.
- **No standalone `server_seq` index.** It is never queried without `user_id`; the composite is smaller and sufficient. Global uniqueness comes from the sequence itself.
- **Write overhead** is two btree indexes + one small partial index per table, acceptable for low-write user data.

### Table-specific constraints

| Table                    | Constraint / Index              | Type          | Column(s)                         | Condition / Details                                                                                                                              | Purpose                                                                    |
| :----------------------- | :------------------------------ | :------------ | :-------------------------------- | :----------------------------------------------------------------------------------------------------------------------------------------------- | :------------------------------------------------------------------------- |
| **`phrase_groups`**      | `ck_phrase_groups_name`         | Check         | `name`                            | `length(name) BETWEEN 1 AND 80`                                                                                                                  | Input bound                                                                |
| **`favorite_phrases`**   | `idx_favorite_phrases_group`    | Index         | `(user_id, group_id)`             | Partial: `WHERE group_id IS NOT NULL`                                                                                                            | Export grouping and optional server-side filtering. No FK (see notes)      |
|                          | `ck_favorite_phrases_text`      | Check         | `text`                            | `length(text) BETWEEN 1 AND 500`                                                                                                                 | Input bound                                                                |
| **`user_settings`**      | `ck_user_settings_singleton`    | Check         | `id`                              | `id = '00000000-0000-0000-0000-000000000001'`                                                                                                    | At most one settings row per user, so two devices can never fork it        |
|                          | `ck_user_settings_storage_mode` | Check         | `storage_mode`                    | `IN ('TRANSLATED_ONLY','FULL_DIALOGUE')`                                                                                                         | Closed value set                                                           |
|                          | `ck_user_settings_prefs_size`   | Check         | `preferences`                     | `pg_column_size(preferences) <= 4096`                                                                                                            | Bound the free-form blob                                                   |
| **`emergency_config`**   | `ck_emergency_config_singleton` | Check         | `id`                              | `id = '00000000-0000-0000-0000-000000000001'`                                                                                                    | Same singleton rule                                                        |
|                          | `ck_emergency_config_countdown` | Check         | `countdown_seconds`               | `BETWEEN 3 AND 30`                                                                                                                               | Matches F7 cancel countdown                                                |
| **`emergency_contacts`** | `ck_emergency_contacts_live`    | Check         | `name_enc, phone_enc, deleted_at` | `(deleted_at IS NULL AND name_enc IS NOT NULL AND phone_enc IS NOT NULL) OR (deleted_at IS NOT NULL AND name_enc IS NULL AND phone_enc IS NULL)` | Live rows must carry ciphertext; tombstones carry none (no PII retained)   |
| **`erasure_requests`**   | `pk_erasure_requests`           | Primary Key   | `id`                              | UUID B-tree                                                                                                                                      | Unique request identifier                                                  |
|                          | `idx_erasure_requests_user_ref` | Index         | `user_ref`                        | B-tree                                                                                                                                           | Look up whether a deletion for a given former user was recorded            |
|                          | `idx_erasure_requests_status`   | Partial Index | `(status, requested_at)`          | `WHERE status <> 'COMPLETED'`                                                                                                                    | Find stuck or failed erasures for retry/alerting. Excludes the common case |
|                          | `ck_erasure_requests_status`    | Check         | `status`                          | `IN ('IN_PROGRESS','COMPLETED','FAILED')`                                                                                                        | Closed value set                                                           |
| **`event_outbox`** (V16) | `idx_event_outbox_user_id`      | Partial Index | `user_id`                         | `WHERE user_id IS NOT NULL AND status = 'PENDING'`                                                                                               | Erasure cancels a user's still-pending notification emails                 |

## 5. Schema notes

- **Composite keys and tenancy.** Every synced PK is `(user_id, id)` with a client-generated UUID `id`, so offline creation needs no server round trip and two users can never collide or read each other's rows. Every repository method takes `user_id` from the JWT, never from the request body.
- **Singleton tables.** `user_settings` and `emergency_config` use a fixed `id` so concurrent offline creation on two devices converges on one row instead of two competing rows.
- **No FK from `favorite_phrases.group_id` to `phrase_groups`.** Offline devices push in arbitrary order and a group may be tombstoned while favorites still point at it. A hard FK would reject valid pushes. The client treats a missing or deleted group as "ungrouped". Pushing groups before favorites is recommended but not required.
- **`server_seq` assignment.** `server_seq` is set from `sync_server_seq` on every accepted insert, update, and tombstone. Stale (rejected) pushes do not consume a sequence value. Out-of-order commit visibility is handled by a per-user advisory lock during push (see [decisions-and-flows.md](decisions-and-flows.md#d3-cursor-and-server_seq-safety)).
- **Tombstones.** A delete sets `deleted_at` (server time) and bumps `server_seq`. The row stays so other devices learn of the delete. Content columns are nulled or blanked where nullable; `emergency_contacts` ciphertext is always cleared. Tombstones are hard-purged after 180 days. A later write with a newer `client_updated_at` resurrects a tombstoned row (clears `deleted_at`).
- **`emergency_contacts` encryption.** AES-256-GCM applied in the application layer (JPA `AttributeConverter`), not by Postgres. Stored value is `iv(12 bytes, random) || ciphertext || tag(16 bytes)`. AAD is `user_id || id || column_name`, which binds ciphertext to its row and column. The key comes from an environment variable (`sawt.sync.encryption.keys.<n>`); `enc_key_id` records the key version to support rotation. Keys are never committed.
- **`erasure_requests` has no FK to `users`.** The record must outlive the deleted user. It stores only an opaque `user_ref` UUID: no email, name, or IP. It is not itself personal data once the user row is gone and is kept as proof of erasure.
- **`audit_log.user_id` is `ON DELETE SET NULL`** (V1). Erasure therefore leaves anonymized audit rows until the 90-day retention purge. An `ACCOUNT_ERASED` event is written with `user_id` NULL and `metadata.erasure_request_id`.
- **`event_outbox.user_id`** (new, nullable, no FK) lets erasure cancel `PENDING` rows that would still email the deleted user and null their payloads. Existing rows keep `NULL`; V1 event writers set it going forward.
- **Cascade coverage.** Every user-owned table references `users(id)` with `ON DELETE CASCADE`. Deleting the `users` row removes `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, and all five synced tables. Phase 5 adds its tables and S3/R2 prefixes as extra erasure steps; the `steps` JSON in `erasure_requests` is designed to record them.
