# Backend V1 ERD (Phase 1)

Draft schema for the eight Phase 1 tables (`V1`–`V8` migrations). Migrations are the source of truth once they exist.
For visual architectural layout alongside the API contract, see [v1-design.excalidraw](v1-design.excalidraw).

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
```

## Detailed Constraints & Indexes Specification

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

## Notes

- All foreign keys reference `users.id` or `devices.id`. `audit_log.user_id` uses `ON DELETE SET NULL`; every other user-owned table cascades on user delete, which Phase 2 account erasure relies on. `event_outbox` is a standalone infrastructure table with no FK to `users`.
- `audit_log` rows are retained for 90 days (`sawt.audit.retention-days`, batch-purged daily). `LOGIN_FAILED` and `RATE_LIMIT_EXCEEDED` are written in independent (`REQUIRES_NEW`) transactions so they survive caller rollbacks.
- `event_outbox.payload` is nulled immediately once `SENT`; `SENT` rows are purged after 7 days and `DEAD` rows after 24 hours.
- Tokens (refresh and one-time) are stored hashed only (SHA-256).
- `users` holds auth data only. Personal data, profile picture, and language preferences live in `user_profiles`, created at signup with the user's name and default avatar URL (generated from name, e.g. `https://ui-avatars.com/api/?name={firstName}+{lastName}`). Synced settings come later as Phase 2 `user_settings`.
- `setup_progress` is created together with the user, with `current_step = CONNECTION`.
- `refresh_tokens.family_id` and `replaced_by_id` support rotation and reuse detection.
- Each new verification or reset token invalidates earlier unused ones of the same `type` for that user via `idx_one_time_tokens_user_type`.
