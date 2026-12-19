# Backend V2: Synchronization & Account Data Rights Decisions and Flows

This document is the engineering rationale and Graduation Project (GP) defense reference for Sawt's Phase 2 (`V2`) backend (`com.sawt.sync` and `com.sawt.account`). For each core mechanism, it explains **what the concept is**, **why Sawt needs it**, **how it is implemented and handled**, **why alternatives were rejected**, **trade-offs and failure modes**, and **step-by-step runtime flow diagrams**.

- **Structural blueprint, endpoints & Phase 2 ERD:** [design.md](design.md)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation & verification tracker:** [checklist.md](checklist.md)
- **Phase 1 security baseline:** [../v1/decisions-and-flows.md](../v1/decisions-and-flows.md)

## Contents

- [1. Local-First Architecture with PowerSync & User-Scoped UUID Keys](#1-local-first-architecture-with-powersync--user-scoped-uuid-keys)
- [2. Conflict Resolution: Whole-Row LWW & Clock-Skew Clamping](#2-conflict-resolution-whole-row-lww--clock-skew-clamping)
- [3. PowerSync Replication, Sync Rules & Custom JWT/JWKS Auth](#3-powersync-replication-sync-rules--custom-jwtjwks-auth)
- [4. Upload Connector Validation, Soft References & Resource Caps](#4-upload-connector-validation-soft-references--resource-caps)
- [5. Tombstones for Delete-vs-Edit LWW & Indefinite Server Retention](#5-tombstones-for-delete-vs-edit-lww--indefinite-server-retention)
- [6. Emergency Contacts Storage & Immediate Tombstone PII Hygiene](#6-emergency-contacts-storage--immediate-tombstone-pii-hygiene)
- [7. Staged Account Erasure Pipeline](#7-staged-account-erasure-pipeline)
- [8. End-to-End Multi-Device Convergence & Verification](#8-end-to-end-multi-device-convergence--verification)
- [9. References](#9-references)

---

## 1. Local-First Architecture with PowerSync & User-Scoped UUID Keys

### 1.1 What It Is

In a traditional **Cloud-First (Request/Response)** app, creating or editing a record requires an immediate HTTP call to the server; if the phone has no internet, the action fails or blocks. In a **Local-First Architecture**, the mobile device's local database (Android Room / SQLite) is the primary source of truth for the UI. Reads and writes happen instantaneously on-device (<1 ms), while **PowerSync** streams server changes down from PostgreSQL and queues local mutations to upload through a Spring Boot upload connector whenever connectivity is available.

### 1.2 Problem & Context in Sawt

Sawt is an assistive communication and emergency safety system for Deaf and speech-impaired users. A user must be able to access and edit their **Favorite Phrases**, **Phrase Groups**, **User Settings**, **Emergency SOS Configuration**, and **Emergency Contacts** inside an elevator, hospital basement, or metro station with zero cellular signal, and have those changes seamlessly converge across their phone and tablet when back online.

### 1.3 Our Decision & Handling Techniques

- **Five Synced Entities in Phase 2:**
  | Entity / Table Name | Cardinality | ID Strategy |
  | :--- | :--- | :--- |
  | `phrase_groups` | Collection (max 50 live/user) | Client-generated UUIDv4 |
  | `favorite_phrases` | Collection (max 500 live/user) | Client-generated UUIDv4 |
  | `user_settings` | Singleton (1 row/user) | `id = user_id` (`CHECK (id = user_id)`) |
  | `emergency_config` | Singleton (1 row/user) | `id = user_id` (`CHECK (id = user_id)`) |
  | `emergency_contacts` | Collection (max 10 live/user) | Client-generated UUIDv4 |
- **Single-Column Primary Key `id UUID PRIMARY KEY` (PowerSync Requirement):**
  - PowerSync's sync protocol requires every synced table (in both PostgreSQL and client SQLite/Room) to have a single-column `id` primary key.
  - Using native PostgreSQL `UUID` keeps Phase 2 100% consistent with Phase 1 (`users.id`, `devices.id`) with zero extra ID libraries.
- **Deterministic Singleton ID (`id = user_id`):**
  - If two offline devices both initialized `user_settings` with random UUIDs, the user would end up with two conflicting settings rows.
  - Enforcing `CONSTRAINT ck_user_settings_singleton CHECK (id = user_id)` (and the same for `emergency_config`) guarantees every device belonging to the same user deterministically upserts the exact same row offline while remaining globally unique across all users in a single-column `id` primary key.
- **User Isolation & Indexing (`user_id` + Upload Connector Ownership Check):**
  - Every synced table carries `user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE` with a B-tree index `idx_<t>_user_id (user_id)` (serving PowerSync sync rules, per-user cap checks, and `ON DELETE CASCADE`).
  - The Spring Boot upload connector extracts `jwtUserId` exclusively from the verified Access JWT `sub` claim (never trusting `user_id` from the request body). If an upload references an existing `id` owned by a different user (`row.user_id != jwtUserId`), the connector rejects it with `403 Forbidden` without mutating or leaking the row.

### 1.4 Alternatives Considered & Why Rejected

- **Composite Primary Key `(user_id, id)` with Fixed Singleton UUID (`00000000-...-0001`):** Incompatible with PowerSync's single-`id` PK requirement without hacking synthetic `"user_id:record_id"` concatenated keys into Sync Rules, Room, and the upload connector.
- **ULID (`TEXT`) Primary Keys:** Compatible with PowerSync and time-sortable, but introduces mixed ID types (`TEXT` in Phase 2 vs. `UUID` in Phase 1) and extra ULID libraries/validators on both Android and Spring Boot for negligible B-tree benefit at Sawt's per-user row caps.
- **Server-Assigned Auto-Increment IDs (`BIGSERIAL`):** Requires offline clients to invent temporary negative IDs and rewrite all local foreign keys (`group_id`) after syncing with the server.

### 1.5 References

- [Kleppmann et al., "Local-First Software: You Own Your Data, in spite of the Cloud" (Ink & Switch)](https://www.inkandswitch.com/local-first/)
- [PowerSync Documentation — Architecture & Schema](https://docs.powersync.com/)

---

## 2. Conflict Resolution: Whole-Row LWW & Clock-Skew Clamping

### 2.1 What It Is

PowerSync handles streaming downloads and local upload queuing, **not** conflict resolution. When Device A and Device B are both offline and edit the same record `R`, a **write-write conflict** occurs when their uploads reach the Spring Boot upload connector. **Whole-Row Last-Write-Wins (LWW)** resolves conflicts deterministically by attaching a wall-clock timestamp and device identifier `(client_updated_at, device_id)` to every row mutation and defining a strict **total ordering** across all edits.

### 2.2 Problem & Context in Sawt

Network delivery order is unpredictable: Device A might edit a phrase at `10:00` while on a train (offline) and upload it at `12:00`, whereas Device B edited the same phrase at `11:00` (online) and uploaded it at `11:00`. If the upload connector blindly overwrote rows in **server-arrival order**, Device A's stale `10:00` edit arriving at `12:00` would overwrite Device B's newer `11:00` edit.

### 2.3 Our Decision & Handling Techniques

1. **Deterministic Lexicographical Comparison `(client_updated_at, device_id)`:**
   - Given an incoming record $R_{\text{in}}$ and existing server record $R_{\text{db}}$ (verified to belong to `jwtUserId`):
     - **Incoming Wins ($R_{\text{in}} > R_{\text{db}}$):** If `in.client_updated_at > db.client_updated_at`, OR (`in.client_updated_at == db.client_updated_at` AND `in.device_id > db.last_modified_device_id`). The connector updates the row in PostgreSQL and returns `APPLIED`. PowerSync replicates the update to all of the user's devices.
     - **Idempotent Replay ($R_{\text{in}} == R_{\text{db}}$):** If both `client_updated_at` and `device_id` match the stored row, the client is retrying an upload whose HTTP response was lost. The connector performs no write and returns `APPLIED`.
     - **Incoming Loses ($R_{\text{in}} < R_{\text{db}}$):** The incoming edit is older than the server's state. The connector performs **no** mutation and returns `STALE` (allowing PowerSync's upload queue to complete/drop the stale entry while PowerSync streams the winning server row back to the device).
2. **Clock-Skew Clamping & Stale Bounds:**
   - Because `client_updated_at` comes from the phone's wall clock, a device with its clock accidentally set to the year `2030` would permanently win every LWW comparison ("future-timestamp poisoning").
   - **Future Clamp (`+5 minutes`):** If `in.client_updated_at > server_now + 5 minutes`, the connector clamps `client_updated_at = server_now + 5 minutes` before running the LWW comparison. Clamping preserves the user's edit without stalling PowerSync's upload queue.
   - **Ancient Rejection (`-1 year`):** If `in.client_updated_at < server_now - 365 days`, the upload is rejected with `400 Bad Request` (`VALIDATION_ERROR`).

```mermaid
flowchart TD
    In["Incoming Upload Record<br/>(id, op, clientUpdatedAt, deviceId, deleted, data)"] --> Skew{"Check Clock Skew vs. server_now"}
    Skew -->|"< server_now - 1 year"| Reject["400 Bad Request<br/>(Clock too far in past)"]
    Skew -->|"> server_now + 5 min"| Clamp["Clamp clientUpdatedAt = server_now + 5 min"]
    Skew -->|"Within [-1y, +5m]"| Lookup["Lookup existing row by PK (id)"]
    Clamp --> Lookup

    Lookup --> Exists{"Row exists in DB?"}
    Exists -->|"No"| Insert["INSERT row with user_id = jwtUserId<br/>Return status = APPLIED"]
    Exists -->|"Yes"| Owner{"row.user_id == jwtUserId?"}
    Owner -->|"No"| Forbidden["403 Forbidden<br/>(Cross-user ID collision / probe)"]
    Owner -->|"Yes"| Compare{"Compare (in.ts, in.deviceId)<br/>vs. (db.ts, db.deviceId)"}

    Compare -->|"in > db<br/>(Newer timestamp or tie-break win)"| Update["UPDATE row in Postgres<br/>Return status = APPLIED"]
    Compare -->|"in == db<br/>(Exact retry replay)"| Replay["No DB write<br/>Return status = APPLIED (Idempotent)"]
    Compare -->|"in < db<br/>(Older edit lost LWW)"| Stale["No DB write<br/>Return status = STALE<br/>(PowerSync streams server winner)"]
```

### 2.4 Alternatives Considered & Why Rejected

- **Field-Level LWW (Per-Column Timestamps):** Doubles editable columns on every synced table and adds per-field SQL merge complexity across Postgres, Room, and the upload connector. Rejected in favor of whole-row simplicity.
- **Hybrid Logical Clocks (HLC) + Rejecting Future Timestamps:** Requires persisted HLC state management on Android, and rejecting future-clock writes with `400` forces the PowerSync upload queue to discard user edits instead of clamping them safely.
- **CRDTs (Conflict-Free Replicated Data Types):** Overkill for single-user phrases, settings, and contacts where concurrent offline editing of the same long text field does not occur.
- **Manual User Conflict Prompts (`409 Conflict`):** Degrades accessibility on a mobile assistive communication app.

### 2.5 Trade-offs & Defense Q&A

- **Whole-Record LWW vs. Field-Level Merge:** Because LWW operates at the row level, if Device A toggles `haptics_enabled = false` offline at `10:01` and Device B updates `preferences` offline at `10:02` in `user_settings`, Device B's whole row wins at `10:02`. This is an explicit simplicity trade-off for Phase 2; if independent toggling becomes frequent, settings can be decomposed into per-key rows without changing the sync protocol.

### 2.6 References

- [Martin Kleppmann, _Designing Data-Intensive Applications_ (Chapter 5: Replication — "Last Write Wins")](https://dataintensive.net/)

---

## 3. PowerSync Replication, Sync Rules & Custom JWT/JWKS Auth

### 3.1 What It Is

Instead of writing and maintaining a custom `SyncOutbox`, `SyncCursor`, `sync_server_seq`, per-user `pg_advisory_xact_lock`, `/pull` pagination endpoints, and new-device bootstrap logic, Sawt uses **PowerSync** as the sync engine between PostgreSQL and Android Room/SQLite.

### 3.2 Problem & Context in Sawt

Hand-written incremental pull engines are notorious for subtle bugs (out-of-order sequence visibility, missed rows across page boundaries, crash-inconsistent cursor advancement, and separate full-bootstrap code paths for newly signed-in devices). Using PowerSync gives Sawt real-time streaming sync and automatic new-device bootstrap out of the box while keeping PostgreSQL as the single source of truth.

### 3.3 Our Decision & Handling Techniques

1. **PostgreSQL Logical Replication to PowerSync:**
   - PowerSync connects to PostgreSQL via logical replication (WAL publication covering the 5 Phase 2 synced tables) and maintains user-scoped sync buckets.
2. **User-Scoped Sync Rules (Live Rows Only):**
   - PowerSync Sync Rules filter every synced table by `user_id = bucket.user_id AND deleted_at IS NULL`:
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
   - **Free New-Device Bootstrap:** When a user signs in on a new phone, PowerSync downloads their current bucket snapshot and then streams live changes automatically.
3. **Custom Spring Security JWT / JWKS Auth Bridge (No External IdP):**
   - Sawt keeps its Phase 1 `com.sawt.auth` slice (Spring Security + Argon2id + 15-minute Access JWTs + DB-backed revocable `refresh_tokens` + `devices`).
   - Spring Boot exposes `GET /.well-known/jwks.json` (`JwksController`) and reuses the 15-minute `RS256` Access JWT (`sub = user_id`, `aud = sawt-clients`, `iss = sawt-api`, `kid`), avoiding a separate `/api/v1/sync/token` endpoint.
   - Revoking a device's refresh token in `com.sawt.auth` prevents it from obtaining new short-lived PowerSync tokens.
4. **Android Room + PowerSync Integration:**
   - Room runs on top of SQLite integrated with the PowerSync Kotlin SDK.
   - Because PowerSync's Room integration is in beta, **Room initializes its schema before PowerSync starts**.
   - All writes go through Android repository classes (never directly to DAOs from UI), and DAOs expose Kotlin `Flow`s so Jetpack Compose recomposes automatically when PowerSync streams updates.

```mermaid
sequenceDiagram
    autonumber
    participant D1 as Device A (Android Room + PowerSync)
    participant API as Spring Boot Upload Connector
    participant PG as PostgreSQL (Source of Truth)
    participant PS as PowerSync Service
    participant D2 as Device B (Android Room + PowerSync)

    D1->>D1: Write phrase locally to Room (<1 ms)<br/>PowerSync queues CRUD mutation
    D1->>API: POST /api/v1/sync/upload (Bearer JWT + deviceId + batch)
    API->>PG: Verify user/device, run Whole-Row LWW, UPSERT
    API-->>D1: 200 OK (APPLIED / STALE per record)
    PG-->>PS: Logical Replication (WAL stream)
    PS-->>D2: Stream bucket diff in real time
    D2->>D2: Apply to local SQLite -> Room Flow emits -> Compose recomposes
```

### 3.4 Alternatives Considered & Why Rejected

- **Custom Push/Pull Sync (`SyncOutbox` + `SyncCursor` + `sync_server_seq` + `pg_advisory_xact_lock`):** Full internal control, but adds weeks of custom sync-engine plumbing, polling/WebSocket transport, and concurrency-testing burden on both backend and Android.
- **Switching Auth to Firebase Auth / Auth0 / Keycloak:** Unnecessary because Phase 1 Spring Security + JWT is already built and PowerSync natively accepts custom JWTs via JWKS.

### 3.5 Trade-offs

- **PowerSync Service Dependency:** Adds PowerSync (managed cloud or self-hosted container) plus Postgres `wal_level = logical` to the deployment topology.
- **Beta Room Integration:** Requires strict initialization ordering (Room creates schema before PowerSync starts).

---

## 4. Upload Connector Validation, Soft References & Resource Caps

### 4.1 What It Is

When an Android device comes back online, PowerSync drains its local CRUD queue by calling Sawt's Spring Boot upload connector (`POST /api/v1/sync/upload`). In an eventually consistent offline system, child records (`favorite_phrases`) may reference parent categories (`phrase_groups.id`) that have not yet been uploaded or that were deleted on another device.

### 4.2 Problem & Context in Sawt

If `favorite_phrases.group_id` had a hard PostgreSQL `FOREIGN KEY` referencing `phrase_groups(id)`, two normal offline scenarios would break with `500 / 409 Foreign Key Violation`:

1. The client uploads a `favorite_phrase` before its `phrase_group`.
2. Device A deletes a `phrase_group` while Device B creates a new `favorite_phrase` in that group offline and uploads it later.

### 4.3 Our Decision & Handling Techniques

- **Soft Reference (`group_id` without Hard FK):** `favorite_phrases.group_id` is indexed by partial composite index `idx_favorite_phrases_group (user_id, group_id) WHERE group_id IS NOT NULL`, with **no database foreign key constraint**. If a referenced group is missing or tombstoned, the client UI renders the phrase under _"Ungrouped"_ without ever failing an upload.
- **Atomic Batch Processing & Intra-Batch Deduplication:**
  - Each upload batch accepts up to **100 operations** (max body **256 KB**; larger payloads return `413 SYNC_BATCH_TOO_LARGE`).
  - If a batch contains multiple operations for the same `(entity, id)`, the connector collapses them to the entry with the highest `(client_updated_at, device_id)` before applying.
  - If any record violates schema validation (`400`) or per-user resource caps (`422 SYNC_LIMIT_EXCEEDED`), the transaction rolls back cleanly.
- **Device Ownership Verification:** The `deviceId` in the upload payload is verified against `com.sawt.user`'s `devices` table (`403 Forbidden` if the device does not belong to the authenticated user).
- **Per-User Live Record Caps:**
  - `phrase_groups`: max **50** live (`deleted_at IS NULL`) rows per user.
  - `favorite_phrases`: max **500** live rows per user.
  - `emergency_contacts`: max **10** live rows per user.

---

## 5. Tombstones for Delete-vs-Edit LWW & Indefinite Server Retention

### 5.1 What It Is

With PowerSync filtering `WHERE user_id = bucket.user_id AND deleted_at IS NULL`, setting `deleted_at = now()` in PostgreSQL automatically causes PowerSync to remove that row from every other device's local SQLite database. However, **PostgreSQL still retains the soft-deleted row as a Tombstone** (`deleted_at IS NOT NULL`) rather than executing a hard `DELETE`.

### 5.2 Problem & Context in Sawt

If PostgreSQL hard-deleted a row immediately when Device A deleted it at `10:15`, and Device B (offline since `09:50`) later uploaded an older edit from `10:00`, the upload connector would see "row does not exist" and accidentally **resurrect** the deleted phrase! Keeping the tombstone in PostgreSQL preserves `client_updated_at = 10:15` so LWW compares `10:00 < 10:15` and rejects the stale edit.

### 5.3 Our Decision & Handling Techniques

1. **Tombstone Creation & Resurrection:**
   - Uploading a delete sets `deleted_at = server_now`, updates `client_updated_at` and `last_modified_device_id`, and immediately wipes PII columns on `emergency_contacts` (`name = NULL, phone = NULL`).
   - Because PowerSync Sync Rules filter `AND deleted_at IS NULL`, PowerSync immediately removes the row from all connected devices — Android Room DAOs do not store tombstones or filter `deleted_at`.
   - If another offline device edits the record with a `client_updated_at` **strictly newer** than the tombstone's `client_updated_at`, LWW allows the newer edit to **resurrect** the record (`deleted_at = NULL`), and PowerSync streams it back to all devices.
2. **Indefinite Tombstone Retention (No Purge Job):**
   - Tombstones are kept in PostgreSQL without a scheduled purge job (`TombstonePurgeJob` is omitted). At Sawt's single-user scale (capped at 500 phrases / 50 groups / 10 contacts), tombstone storage is negligible, and keeping them guarantees a device offline for >180 days can never accidentally resurrect a deleted record.
   - Because PowerSync automatically reconciles bucket snapshots on reconnect, no manual 180-day client full-resync rule is required.
   - When a user invokes **Account Erasure (`DELETE /api/v1/users/me`)**, `ON DELETE CASCADE` hard-deletes all live rows **and** all tombstones.

```mermaid
sequenceDiagram
    autonumber
    participant A as Device A
    participant API as Spring Boot Connector
    participant PG as PostgreSQL
    participant PS as PowerSync
    participant B as Device B

    A->>API: Upload Delete Phrase P1 (clientUpdatedAt = 10:15)
    API->>PG: UPDATE favorite_phrases SET deleted_at = now(), client_updated_at = 10:15
    API-->>A: APPLIED
    PG-->>PS: WAL update (P1 no longer matches deleted_at IS NULL)
    PS-->>B: Remove P1 from Device B local SQLite

    Note over B: Suppose Device B had edited P1 offline at 10:00 before syncing
    B->>API: Upload Edit Phrase P1 (clientUpdatedAt = 10:00)
    API->>PG: Compare 10:00 < 10:15 (tombstone wins!)
    API-->>B: STALE (no write; P1 stays deleted)
```

---

## 6. Emergency Contacts Storage & Immediate Tombstone PII Hygiene

### 6.1 Problem & Context in Sawt

`emergency_contacts` stores the names and phone numbers of family members or caregivers who receive emergency SOS alerts (`F7`). The Android app syncs these contacts into its local Room database so it can dispatch silent emergency SMS even without internet access.

### 6.2 Our Decision & Handling Techniques

- **Standard `VARCHAR` Columns (`name`, `phone`):** Protected by TLS in transit and database disk encryption at rest—matching `users.email` and `user_profiles`—and avoiding operational key-management overhead in PostgreSQL.
- **Immediate PII Wipe on Tombstone:**
  - Enforced at the database level by `ck_emergency_contacts_live`: when `deleted_at IS NOT NULL`, both `name` and `phone` **must** be `NULL`.
  - Because tombstones are retained indefinitely in PostgreSQL for LWW safety (§5), wiping `name` and `phone` immediately on delete ensures deleted caregivers' personal data is never retained.
- **Log & Audit Redaction:** Contact `name` and `phone` values are never logged in application logs or `audit_log` metadata.

### 6.3 Alternatives Considered & Why Rejected

- **Application-Layer AES-256-GCM + AAD Binding:** Evaluated and deferred to avoid key-management and DB-debugging overhead for an MVP when TLS + disk encryption at rest + immediate tombstone PII nulling already satisfy the data-protection requirements.

---

## 7. Staged Account Erasure Pipeline

### 7.1 What It Is

Modern data-protection regulations (GDPR Article 17, Egyptian Personal Data Protection Law No. 151 of 2020) grant users the **Right to Erasure / "Right to be Forgotten" (`DELETE /api/v1/users/me`)**: permanently purging the user's account and personal data across all storage engines, while leaving a non-identifying operational proof that the erasure request was fulfilled.

### 7.2 Problem & Context in Sawt

Because Sawt uses **Vertical Slice Architecture**, `com.sawt.account` must not directly import the package-private JPA repositories of `com.sawt.user`, `com.sawt.auth`, or `com.sawt.sync`. At the same time, account deletion spans multiple resources (cancelling pending outbox emails, revoking sessions, and deleting PostgreSQL tables). If a step fails halfway through, the system must record the failure and allow safe, idempotent retry.

### 7.3 Our Decision & Handling Techniques

#### A. Open-Closed Cross-Slice SPI (`ErasureStep`)

- `com.sawt.account.spi` defines the `ErasureStep` Spring interface (ordered via `@Order`): each slice/storage layer registers an idempotent deletion step. Adding new storage cleanup later requires only adding a new `ErasureStep` bean—zero changes to `ErasureService` (**Open-Closed Principle**).

#### B. Hybrid Account Erasure Pipeline (30-Day Grace Period + Scheduled Purge Job)

Sawt uses a **hybrid deletion model**: `DELETE /api/v1/users/me` immediately locks the account, revokes all sessions, and schedules hard deletion after a **30-day grace period** (`PENDING_DELETION`); a background worker (`AccountErasurePurgeJob`) executes the irreversible hard-delete once the grace period expires (satisfying GDPR's 30-day erasure window while protecting users from accidental or malicious single-click loss).

> **At a Glance (High-Level Flow):**
> A deletion request locks the account and starts a 30-day grace period. During that window, the user can sign in and confirm cancellation to restore their account. Once the grace period expires, a background worker permanently removes the user's data and sends a final confirmation email.
>
> ```mermaid
> sequenceDiagram
>     actor User
>     participant App as Mobile App / API
>     participant DB as Database
>     participant Worker as Background Worker
>     participant Mail as Email Service
>
>     User->>App: Request account deletion (re-authenticate)
>     App->>DB: Mark account pending deletion & record request (+30d)
>     App->>DB: Revoke sessions & cancel pending emails
>     App->>Mail: Send "Scheduled for deletion" email
>     App-->>User: Account deactivated (grace period started)
>
>     alt User cancels within 30 days
>         User->>App: Attempt to sign in
>         App-->>User: Prompt to confirm cancellation (shows deadline)
>         User->>App: Confirm cancellation
>         App->>DB: Restore account & mark request cancelled
>         App-->>User: Account restored (can sign in normally)
>     else Grace period expires
>         Worker->>DB: Periodically check for due or failed requests
>         Worker->>DB: Permanently delete user & all related data
>         Worker->>DB: Record deletion as completed (no PII)
>         Worker->>Mail: Send "Account permanently deleted" email
>     end
> ```

##### Data Inventory (Where User Data Lives)

| Store / System                      | User Data Held                                                                                                                                                           | Deletion Behavior                                                                                                                                                   |
| :---------------------------------- | :----------------------------------------------------------------------------------------------------------------------------------------------------------------------- | :------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **PostgreSQL (user-owned)**         | `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts` | Hard-deleted via `ON DELETE CASCADE` from `users(id)` when the purge job runs. Safe because all tables are single-user owned (no shared/team/financial records).    |
| **PostgreSQL (`audit_log`)**        | Security events (`ip_address`, `user_agent`, redacted `metadata`)                                                                                                        | `ON DELETE SET NULL` on `user_id`; anonymized rows retained for 90 days until `AuditRetentionJob` purges them.                                                      |
| **PostgreSQL (`event_outbox`)**     | Pending verification/reset email payloads                                                                                                                                | `PENDING` rows marked `DEAD` and `payload` nulled immediately on request and again during purge (`V18` `idx_event_outbox_user_id`).                                 |
| **PostgreSQL (`erasure_requests`)** | Opaque `user_ref`, `requested_by`, `status`, `steps`, timestamps (zero PII)                                                                                              | **Deletion Ledger** (`V17`, no FK). Survives hard-delete as GDPR proof and is re-applied after any DB backup restore so erased users are never resurrected.         |
| **PowerSync + Android Room**        | Synced tables + local Room DB & Keystore tokens                                                                                                                          | `PENDING_DELETION` accounts are blocked from syncing/refreshing tokens; on purge, WAL deletes clear synced rows and clients wipe local Room DB & Keystore on `401`. |
| **Redis**                           | Future per-user caches / rate-limit state                                                                                                                                | Plug in `RedisErasureStep` via `ErasureStep` SPI whenever per-user Redis keys are introduced.                                                                       |
| **RabbitMQ / SMTP**                 | In-flight emails + deletion lifecycle notifications                                                                                                                      | Pending outbox emails cancelled; `(email, locale)` captured in memory before hard-delete to send the final confirmation email without storing PII in the ledger.    |

##### Phase A — Deletion Request (`DELETE /api/v1/users/me` → `202 Accepted`)

1. **Step-Up Password Re-Authentication:** Requires the user's current password in the request body (verified via Argon2id; rate-limited to **3 requests/hour** per user). Passwordless / Google-only accounts (`password_hash IS NULL`) are guarded explicitly and rejected with a structured error until Google re-authentication is introduced.
2. **Mark, Lock & Record (`V16` + `V17`):**
   - Sets `users.status = 'PENDING_DELETION'` and `users.delete_after = now() + 30 days`.
   - Inserts `erasure_requests` (`user_ref = userId`, `requested_by = 'USER'`, `status = 'SCHEDULED'`, `delete_after = ...`) and logs `ACCOUNT_ERASE_REQUESTED`.
   - Partial unique index `uq_erasure_requests_active` (`WHERE status IN ('SCHEDULED','IN_PROGRESS')`) prevents concurrent duplicate requests (`409 Conflict`).
3. **Immediate Access Revocation & Notification:**
   - Revokes all `refresh_tokens` immediately (blocking new Access JWTs and PowerSync tokens) and cancels all `PENDING` `event_outbox` rows for the user (`V18`, populated by V1 publishers via `NotificationRequested.userId`).
   - Queues a _"Your account is scheduled for deletion on `<date>` — log in within 30 days to cancel"_ email.
   - Returns `202 Accepted` with `{ status: "PENDING_DELETION", deleteAfter }`.
4. **Centralized Lockout Guard (Preventing Soft-Delete Leaks):**
   - Because an already-issued Access JWT remains cryptographically valid for up to 15 minutes, a centralized post-auth guard checks that the `users` row exists **and** has `status = 'ACTIVE'`, returning `401 Unauthorized` immediately on all `/api/v1/me*`, `/api/v1/users/me*`, and `/api/v1/sync/upload` requests if the user is `PENDING_DELETION` or erased.
   - `uq_users_email` remains enforced during the 30-day grace period so nobody else can register the email and collide with cancellation; the email is freed automatically once the purge job hard-deletes the `users` row.

##### Phase B — Grace-Period Cancellation (`POST /api/v1/auth/cancel-deletion` → `200 OK`)

- If the user attempts `POST /api/v1/auth/login` during the 30-day window, the API returns `403 ACCOUNT_PENDING_DELETION` (including `deleteAfter`) so the app can prompt them to cancel deletion.
- Because active sessions were revoked in Phase A, `POST /api/v1/auth/cancel-deletion` authenticates via `{ email, password }` (rate-limited like login), verifies `status = 'PENDING_DELETION' AND delete_after > now()`, restores `users.status = 'ACTIVE'` / `delete_after = NULL`, marks `erasure_requests.status = 'CANCELLED'`, and logs `ACCOUNT_ERASE_CANCELLED`.

##### Phase C — Scheduled Hard-Delete Purge Job (`AccountErasurePurgeJob`)

1. **Batched Selection & Automatic Retry:** Runs on a schedule, claiming due accounts (`users.status = 'PENDING_DELETION' AND delete_after <= now()`) as well as retryable `FAILED` or stale `IN_PROGRESS` erasures (e.g. >10 minutes old after a JVM crash) in batches (`FOR UPDATE SKIP LOCKED LIMIT 50`) using `idx_users_pending_deletion` and `idx_erasure_requests_status`.
2. **Pre-Delete Snapshot:** Captures `(email, locale)` in memory before deleting `users` so the final confirmation email can be dispatched without ever persisting PII in `erasure_requests`.
3. **Ordered Idempotent `ErasureStep` Execution:**
   - Marks `erasure_requests.status = 'IN_PROGRESS'` (`REQUIRES_NEW`).
   - **Step 1 — `OutboxErasureStep` (`@Order(10)`):** Cancels any remaining `PENDING` `event_outbox` rows and nulls payloads. _(Accepted trade-off: messages already claimed by `OutboxRelay` or queued in RabbitMQ may complete in-flight.)_
   - **Step 2 — `SessionRevocationErasureStep` (`@Order(20)`):** Ensures all `refresh_tokens` are revoked.
   - _(Future external steps—e.g. `RedisErasureStep` at `@Order(50)`—run here while the `users` row still exists.)_
   - **Step 3 (Always Last) — `PostgresUserErasureStep` (`@Order(1000)`):** Deletes the `users` row; `ON DELETE CASCADE` atomically purges all Phase 1 & Phase 2 user-owned tables (live + tombstones), while `audit_log.user_id` becomes `NULL` (`ON DELETE SET NULL`).
4. **Completion, Final Email & Failure Recovery:**
   - **On success:** Updates `erasure_requests` to `status = 'COMPLETED'`, `completed_at = now()`, writes an anonymized `ACCOUNT_ERASED` audit event (`user_id = NULL`, `metadata.erasure_request_id`), and enqueues the final _"Your Sawt account has been permanently deleted"_ confirmation email (with `user_id = NULL`).
   - **On failure:** Records `status = 'FAILED'`, per-step outcomes in `steps` JSON, and `failure_reason` in `REQUIRES_NEW`; the next scheduled run of `AccountErasurePurgeJob` retries safely because every `ErasureStep` is idempotent.
5. **Backups & Deletion Ledger:** Database backups expire on their normal rotation; after any point-in-time restore, operations re-applies `erasure_requests` (`WHERE status = 'COMPLETED'`) by `user_ref` so previously erased accounts are never resurrected.

```mermaid
sequenceDiagram
    autonumber
    participant U as User (Client)
    participant API as AccountController / ErasureService
    participant Job as AccountErasurePurgeJob
    participant Steps as ErasureStep Pipeline (Outbox -> Session -> Postgres)
    participant DB as PostgreSQL

    rect rgb(248, 250, 252)
        Note over U,DB: Phase A - Immediate Lock & Schedule (30-Day Grace Period)
        U->>API: DELETE /api/v1/users/me { password }
        API->>DB: Verify ACTIVE user, password_hash != NULL & Argon2id(password)
        alt Wrong or Missing Password
            API-->>U: 401 Unauthorized
        else Verified
            API->>DB: UPDATE users SET status = PENDING_DELETION, delete_after = now() + 30d
            API->>DB: INSERT erasure_requests (status = SCHEDULED, delete_after) [uq_erasure_requests_active -> 409]
            API->>DB: Revoke refresh_tokens, cancel PENDING event_outbox, log ACCOUNT_ERASE_REQUESTED
            API->>DB: Enqueue "Scheduled for deletion" email
            API-->>U: 202 Accepted { status: PENDING_DELETION, deleteAfter }
        end
    end

    rect rgb(240, 253, 244)
        Note over U,DB: Phase B - Optional Cancellation During 30-Day Grace Period
        U->>API: POST /api/v1/auth/cancel-deletion { email, password }
        API->>DB: Verify PENDING_DELETION & delete_after > now() & Argon2id(password)
        API->>DB: UPDATE users SET status = ACTIVE, delete_after = NULL
        API->>DB: UPDATE erasure_requests SET status = CANCELLED; log ACCOUNT_ERASE_CANCELLED
        API-->>U: 200 OK
    end

    rect rgb(254, 242, 242)
        Note over Job,DB: Phase C - Scheduled Hard-Delete Purge (after delete_after)
        Job->>DB: Claim batch (status = PENDING_DELETION AND delete_after <= now() FOR UPDATE SKIP LOCKED LIMIT 50)
        Job->>DB: Read (email, locale) in memory; [REQUIRES_NEW] erasure_requests = IN_PROGRESS
        Job->>Steps: Run ordered idempotent steps (Outbox @10 -> Session @20 -> Postgres @1000)
        Steps->>DB: DELETE FROM users WHERE id = userId (ON DELETE CASCADE; audit_log.user_id = NULL)
        Job->>DB: [REQUIRES_NEW] erasure_requests = COMPLETED; log ACCOUNT_ERASED (user_id = NULL)
        Job->>DB: Enqueue final "Account Permanently Deleted" confirmation email
    end
```

### 7.4 Alternatives Considered & Why Rejected

- **Soft-Deleting `users` Forever Without Hard Purge:** Violates GDPR Right to Erasure if personal data remains indefinitely in primary tables.
- **Immediate Hard-Delete Without a Grace Period:** Leaves zero recovery path for accidental or coerced deletion, increases mid-erasure race complexity across devices, and risks synchronous HTTP timeouts on multi-step cleanup.
- **Hard-Deleting Everything Without an `erasure_requests` Ledger:** Leaves zero audit proof if a former user or regulator asks whether an erasure request was completed, no state to track multi-store cleanup, and no deletion ledger to re-apply after a database backup restore.

---

## 8. End-to-End Multi-Device Convergence & Verification

### 8.1 Client Sync Lifecycle (Android Room + PowerSync)

1. **Startup:** Android initializes the Room schema first, then connects the PowerSync SDK using a short-lived JWT minted by `com.sawt.auth` / `com.sawt.sync`.
2. **Local Writes:** UI mutations go through Repository classes to Room; PowerSync records them in its local upload queue and calls `POST /api/v1/sync/upload` whenever online.
3. **Live Reads:** Room DAOs expose Kotlin `Flow`s; ViewModels collect them as UI state alongside PowerSync's observable sync status (`synced`, `pending`, `offline`). Compose recomposes automatically as PowerSync applies server diffs.

### 8.2 Verification Matrix

All Phase 2 guarantees are verified through automated unit, slice, and multi-device tests tracked in [checklist.md](checklist.md):

- **LWW & Clock-Skew Unit Tests:** Lexicographical `(client_updated_at, device_id)` tie-breaker, exact replay idempotency, `+5m` future clamp, `-1y` rejection, and tombstone resurrection.
- **Tenancy & Singleton Tests:** Cross-user ID collision rejection (`403 Forbidden`), `CHECK (id = user_id)` singleton enforcement on `user_settings` and `emergency_config`, and device ownership checks.
- **Emergency Contact Tombstone Tests:** `ck_emergency_contacts_live` enforcement and immediate `name`/`phone` nulling on delete.
- **PowerSync Auth & Sync Rules Tests:** JWKS/token validation (`sub`, `aud`) and Sync Rules filtering (`user_id = bucket.user_id AND deleted_at IS NULL`).
- **Erasure Resilience Tests:** Full cascade verification across all 13 V1+V2 user tables (including tombstones), outbox cancellation, post-delete `401` with still-unexpired JWT, and idempotent retry recovery after simulated step failure.

---

## 9. References

- [Kleppmann et al., "Local-First Software: You Own Your Data, in spite of the Cloud"](https://www.inkandswitch.com/local-first/)
- [Martin Kleppmann, _Designing Data-Intensive Applications_ (Replication & Conflict Resolution)](https://dataintensive.net/)
- [PowerSync Documentation — Sync Rules, Custom Auth & Room Integration](https://docs.powersync.com/)
- [PostgreSQL Foreign Key Constraints (`ON DELETE CASCADE` / `SET NULL`)](https://www.postgresql.org/docs/current/ddl-constraints.html#DDL-CONSTRAINTS-FK)
- [OWASP API Security Top 10:2023](https://owasp.org/API-Security/)
- [GDPR Article 17 (Right to Erasure)](https://gdpr-info.eu/art-17-gdpr/) & [Article 20 (Right to Data Portability)](https://gdpr-info.eu/art-20-gdpr/)
