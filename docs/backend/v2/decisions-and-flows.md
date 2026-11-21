# Backend V2: Synchronization & Account Data Rights Decisions and Flows

This document is the engineering rationale and Graduation Project (GP) defense reference for Sawt's Phase 2 (`V2`) backend (`com.sawt.sync` and `com.sawt.account`). For each core mechanism, it explains **what the concept is**, **why Sawt needs it**, **how it is implemented and handled**, **why alternatives were rejected**, **trade-offs and failure modes**, and **step-by-step runtime flow diagrams**.

- **Structural blueprint, endpoints & Phase 2 ERD:** [design.md](design.md)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation & verification tracker:** [checklist.md](checklist.md)
- **Phase 1 security baseline:** [../v1/decisions-and-flows.md](../v1/decisions-and-flows.md)

## Contents

- [1. Local-First Architecture & Composite Multi-Tenant Keys](#1-local-first-architecture--composite-multi-tenant-keys)
- [2. Conflict Resolution: Last-Write-Wins (LWW) & Clock-Skew Clamping](#2-conflict-resolution-last-write-wins-lww--clock-skew-clamping)
- [3. Monotonic Cursor Pagination (`server_seq`) & Per-User Advisory Locks](#3-monotonic-cursor-pagination-server_seq--per-user-advisory-locks)
- [4. Atomic Batch Push, Soft References & Resource Caps](#4-atomic-batch-push-soft-references--resource-caps)
- [5. Tombstone Propagation, 180-Day Retention & Long-Offline Resync](#5-tombstone-propagation-180-day-retention--long-offline-resync)
- [6. Application-Layer Encryption (AES-256-GCM + AAD Binding) for Emergency Contacts](#6-application-layer-encryption-aes-256-gcm--aad-binding-for-emergency-contacts)
- [7. GDPR Data Portability (Streaming Export) & Staged Account Erasure Pipeline](#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline)
- [8. End-to-End Multi-Device Convergence & Verification](#8-end-to-end-multi-device-convergence--verification)
- [9. References](#9-references)

---

## 1. Local-First Architecture & Composite Multi-Tenant Keys

### 1.1 What It Is
In a traditional **Cloud-First (Request/Response)** app, creating or editing a record requires an immediate HTTP call to the server; if the phone has no internet, the action fails or blocks. In a **Local-First Architecture**, the mobile device's local database (Android Room / SQLite) is the primary source of truth for the UI. Reads and writes happen instantaneously on-device (<1 ms), and a background synchronization engine (`SyncOutbox` + `SyncCursor`) exchanges changes with the server whenever connectivity is available.

### 1.2 Problem & Context in Sawt
Sawt is an assistive communication and emergency safety system for Deaf and speech-impaired users. A user must be able to access and edit their **Favorite Phrases**, **Phrase Groups**, **User Settings**, **Emergency SOS Configuration**, and **Emergency Contacts** inside an elevator, hospital basement, or metro station with zero cellular signal, and have those changes seamlessly converge across their phone and tablet when back online.

### 1.3 Our Decision & Handling Techniques
- **Five Synced Entities in Phase 2:**
  | API Entity Slug | Table Name | Cardinality | ID Strategy |
  | :--- | :--- | :--- | :--- |
  | `phrase-groups` | `phrase_groups` | Collection (max 50 live/user) | Client-generated UUIDv4 |
  | `favorite-phrases` | `favorite_phrases` | Collection (max 500 live/user) | Client-generated UUIDv4 |
  | `user-settings` | `user_settings` | Singleton (1 row/user) | Fixed UUID `00000000-0000-0000-0000-000000000001` |
  | `emergency-config` | `emergency_config` | Singleton (1 row/user) | Fixed UUID `00000000-0000-0000-0000-000000000001` |
  | `emergency-contacts` | `emergency_contacts` | Collection (max 10 live/user) | Client-generated UUIDv4 |
- **Client-Generated UUIDs for Collections:** Because devices create records while offline, they cannot ask PostgreSQL for an auto-increment `SERIAL` ID. The Android client generates a random UUIDv4 locally and uses it immediately.
- **Fixed Singleton UUID (`00000000-0000-0000-0000-000000000001`):** If two offline devices both initialized `user_settings` with random UUIDs, the user would end up with two conflicting settings rows. Enforcing a single fixed UUID via a PostgreSQL `CHECK` constraint (`ck_user_settings_singleton`) guarantees both devices always upsert the exact same row.
- **Composite Primary Key `(user_id, id)` with `user_id` Leading:**
  - Every synced table uses `PRIMARY KEY (user_id, id)`.
  - Even if User A and User B both use the fixed singleton ID `00000000-0000-0000-0000-000000000001` (or intentionally submit a colliding UUID), their rows are completely isolated by `user_id` (extracted exclusively from the verified JWT `sub`).
  - Placing `user_id` first in the composite B-tree index means `WHERE user_id = ?` queries (used by push, pull, export, and `ON DELETE CASCADE`) use the primary key index directly without needing a separate `idx_<t>_user_id` index.

### 1.4 Alternatives Considered & Why Rejected
- **Server-Assigned Auto-Increment IDs (`BIGSERIAL`):** Requires offline clients to invent temporary negative IDs and rewrite all local foreign keys (`group_id`) after syncing with the server. Rejected due to high client complexity and race conditions.
- **Single-Column Primary Key `(id)` with Separate `user_id` Column:** Would forbid two users from sharing the fixed singleton ID `00000000-0000-0000-0000-000000000001`, and would allow a malicious client to probe whether another user owns a specific UUID if a query ever forgot `AND user_id = ?`.

### 1.5 References
- [Kleppmann et al., "Local-First Software: You Own Your Data, in spite of the Cloud" (Ink & Switch)](https://www.inkandswitch.com/local-first/)
- [PostgreSQL Multicolumn Indexes](https://www.postgresql.org/docs/current/indexes-multicolumn.html)

---

## 2. Conflict Resolution: Last-Write-Wins (LWW) & Clock-Skew Clamping

### 2.1 What It Is
When Device A and Device B are both offline and edit the same record `R`, a **write-write conflict** occurs when they reconnect. **Last-Write-Wins (LWW)** resolves conflicts deterministically by attaching a logical/wall-clock timestamp and a unique node identifier `(client_updated_at, device_id)` to every mutation and defining a strict **total ordering** across all edits.

### 2.2 Problem & Context in Sawt
Network packet delivery order is unpredictable: Device A might edit a phrase at `10:00` while on a train (offline) and push it at `12:00`, whereas Device B edited the same phrase at `11:00` (online) and pushed it at `11:00`. If the server simply overwrote rows in **server-arrival order**, Device A's stale `10:00` edit arriving at `12:00` would overwrite Device B's newer `11:00` edit!

### 2.3 Our Decision & Handling Techniques
1. **Deterministic Lexicographical Comparison `(client_updated_at, device_id)`:**
   - Given an incoming record $R_{\text{in}}$ and existing server record $R_{\text{db}}$:
     - **Incoming Wins ($R_{\text{in}} > R_{\text{db}}$):** If `in.client_updated_at > db.client_updated_at`, OR (`in.client_updated_at == db.client_updated_at` AND `in.device_id > db.last_modified_device_id`). The server updates the row, assigns a new `server_seq`, and returns status `APPLIED`.
     - **Idempotent Replay ($R_{\text{in}} == R_{\text{db}}$):** If both `client_updated_at` and `device_id` are identical to the stored row, the client is simply retrying a push whose HTTP response was lost. The server returns `APPLIED` with the **existing** `server_seq` without bumping the sequence or rewriting the row.
     - **Incoming Loses ($R_{\text{in}} < R_{\text{db}}$):** The incoming edit is older than the server's state. The server does **not** mutate the database, does **not** consume a `server_seq`, and returns status `STALE` along with the winning server copy so the device can immediately update its local state.
2. **Clock-Skew Clamping & Stale Bounds:**
   - Because `client_updated_at` comes from the phone's wall clock, a device with its clock accidentally set to the year `2030` would permanently win every LWW comparison ("future-timestamp poisoning").
   - **Future Clamp (`+5 minutes`):** If `in.client_updated_at > server_now + 5 minutes`, the server clamps `client_updated_at = server_now + 5 minutes` before running the LWW comparison.
   - **Ancient Rejection (`-1 year`):** If `in.client_updated_at < server_now - 365 days`, the batch is rejected with `400 Bad Request` (`VALIDATION_ERROR`).

```mermaid
flowchart TD
    In["Incoming Push Record<br/>(id, clientUpdatedAt, deviceId, deleted, data)"] --> Skew{"Check Clock Skew vs. server_now"}
    Skew -->|"< server_now - 1 year"| Reject["400 Bad Request<br/>(Clock too far in past)"]
    Skew -->|"> server_now + 5 min"| Clamp["Clamp clientUpdatedAt = server_now + 5 min"]
    Skew -->|"Within [-1y, +5m]"| Lookup["Lookup existing row by PK (user_id, id)"]
    Clamp --> Lookup

    Lookup --> Exists{"Row exists in DB?"}
    Exists -->|"No"| Insert["INSERT row with nextval('sync_server_seq')<br/>Return status = APPLIED"]
    Exists -->|"Yes"| Compare{"Compare (in.ts, in.deviceId)<br/>vs. (db.ts, db.deviceId)"}

    Compare -->|"in > db<br/>(Newer timestamp or tie-break win)"| Update["UPDATE row + nextval('sync_server_seq')<br/>Return status = APPLIED"]
    Compare -->|"in == db<br/>(Exact retry replay)"| Replay["No DB write, keep existing server_seq<br/>Return status = APPLIED (Idempotent)"]
    Compare -->|"in < db<br/>(Older edit lost LWW)"| Stale["No DB write, no sequence bump<br/>Return status = STALE + current server record"]
```

### 2.4 Alternatives Considered & Why Rejected
- **Server-Arrival Timestamp (`server_updated_at`) LWW:** Fails when an offline device reconnects hours later and overwrites newer edits made on another device in the meantime.
- **State- or Operation-Based CRDTs (Conflict-Free Replicated Data Types):** Useful for collaborative real-time text editing (like Google Docs), but adds vector-clock/tombstone metadata per field and complex merge logic that is unnecessary for single-user settings, phrases, and contact records.
- **Rejecting Sync on Conflict (`409 Conflict` with Manual User Prompt):** Asking a user to manually resolve JSON merge conflicts on a mobile screen degrades accessibility. Automatic LWW convergence is seamless.

### 2.5 Trade-offs & Defense Q&A
- **Whole-Record LWW vs. Field-Level Merge:** Because LWW operates at the row level, if Device A toggles `haptics_enabled = false` offline at `10:01` and Device B toggles `history_recording_enabled = false` offline at `10:02` in `user_settings`, Device B's whole row wins at `10:02`. This is an explicit simplicity trade-off for Phase 2; if independent toggling becomes frequent, settings can be decomposed into per-key rows without changing the sync protocol.

### 2.6 References
- [Martin Kleppmann, *Designing Data-Intensive Applications* (Chapter 5: Replication — "Last Write Wins")](https://dataintensive.net/)

---

## 3. Monotonic Cursor Pagination (`server_seq`) & Per-User Advisory Locks

### 3.1 What It Is
To pull only what changed since the last sync, clients pass a **cursor** (`GET /api/v1/sync/{entity}/pull?cursor=1043`). The server assigns every accepted insert, update, or tombstone a monotonically increasing integer `server_seq` from a PostgreSQL `SEQUENCE` (`sync_server_seq`) and returns rows where `server_seq > cursor ORDER BY server_seq ASC LIMIT pageSize`.

However, PostgreSQL sequences have a subtle concurrency hazard known as **out-of-order sequence visibility**:
- Transaction $T_1$ calls `nextval('sync_server_seq')` and gets **`100`**.
- Transaction $T_2$ calls `nextval('sync_server_seq')` and gets **`101`**, commits immediately, and returns fast.
- A client pulls right now, sees row `101`, and advances its cursor to **`101`**.
- Transaction $T_1$ finally commits row **`100`**.
- On the next pull, the client asks for `server_seq > 101`—**permanently skipping row `100`!**

A **PostgreSQL Transactional Advisory Lock (`pg_advisory_xact_lock(key)`)** is an application-defined mutex managed in PostgreSQL RAM that automatically releases when the transaction commits or rolls back.

### 3.2 Problem & Context in Sawt
A user may have two devices pushing changes concurrently, or a single device with overlapping network retries. Sawt must guarantee **zero skipped updates** on incremental pull without locking the entire database across all users.

### 3.3 Our Decision & Handling Techniques
1. **Global Sequence (`sync_server_seq`):** Defined as `BIGINT START 1 INCREMENT 1 CACHE 1`. Every accepted mutation calls `nextval('sync_server_seq')`.
2. **Per-User Transactional Advisory Lock (`pg_advisory_xact_lock`):**
   - At the start of `SyncService.push()`, the service computes a 64-bit lock key from the authenticated `user_id` (`userId.getMostSignificantBits() ^ userId.getLeastSignificantBits()`) and executes `SELECT pg_advisory_xact_lock(:userLockKey)`.
   - This serializes all push transactions **for that single user**, ensuring that for any given `user_id`, sequence numbers are allocated and committed in strict monotonic order!
   - Meanwhile, thousands of **other users** push in parallel with zero lock contention because each user hashes to a different advisory lock key.
3. **Single-Index-Scan Pull Query (`uq_<t>_user_seq`):**
   - Every synced table has a composite unique B-tree index on `(user_id, server_seq)`.
   - The pull query `SELECT ... FROM <t> WHERE user_id = :userId AND server_seq > :cursor ORDER BY server_seq ASC LIMIT :limit + 1` executes as a single **Index Range Scan** with zero in-memory sorting. Fetching `limit + 1` rows tells the server whether `hasMore = true` without running a second `COUNT(*)` query.
4. **Client Atomic Cursor Advancement:**
   - The Android client applies the pulled page to Room and updates `SyncCursor` in **one local SQLite transaction** so a crash mid-page never advances the cursor past unapplied records.

```mermaid
sequenceDiagram
    autonumber
    participant D1 as User's Phone (Tx 1)
    participant D2 as User's Tablet (Tx 2)
    participant API as SyncService
    participant PG as PostgreSQL

    D1->>API: POST /api/v1/sync/favorite-phrases/push
    D2->>API: POST /api/v1/sync/favorite-phrases/push

    API->>PG: Tx 1: SELECT pg_advisory_xact_lock(hash(user_id))
    Note right of PG: Tx 1 acquires per-user lock.<br/>Other users are unaffected!
    API->>PG: Tx 2: SELECT pg_advisory_xact_lock(hash(user_id)) (Waits for Tx 1)

    API->>PG: Tx 1: Assign server_seq = 501, UPSERT rows, COMMIT
    Note right of PG: Tx 1 commits seq 501 & releases lock.<br/>Tx 2 immediately wakes up!

    API->>PG: Tx 2: Assign server_seq = 502, UPSERT rows, COMMIT
    Note right of PG: Seq 501 is guaranteed visible before 502!
```

### 3.4 Alternatives Considered & Why Rejected
- **Timestamp Cursors (`WHERE updated_at > :cursor`):** Two transactions can commit within the same microsecond (causing duplicate or missed rows across page boundaries), and NTP clock adjustments on the server can move wall-clock time backward.
- **Global `SERIALIZABLE` Isolation or Table Lock:** Blocks all users globally and triggers frequent serialization retry failures under load. Per-user advisory locks isolate only the single user whose devices are concurrently pushing.

### 3.5 References
- [PostgreSQL Explicit Locking — Advisory Locks](https://www.postgresql.org/docs/current/explicit-locking.html#ADVISORY-LOCKS)
- [PostgreSQL Sequence Manipulation Functions](https://www.postgresql.org/docs/current/functions-sequence.html)

---

## 4. Atomic Batch Push, Soft References & Resource Caps

### 4.1 What It Is
When a device comes back online after editing multiple records, it sends them in a batch (`POST /api/v1/sync/{entity}/push`). In an eventually consistent offline system, child records (e.g., `favorite_phrases`) may reference parent categories (`phrase_groups.id`) that have not yet been pushed or that were deleted on another device.

### 4.2 Problem & Context in Sawt
If `favorite_phrases.group_id` had a hard PostgreSQL `FOREIGN KEY` referencing `phrase_groups(user_id, id)`, two normal offline scenarios would break with `500 / 409 Foreign Key Violation`:
1. The client pushes `favorite-phrases` before `phrase-groups`.
2. Device A deletes a `phrase_group` (turning that row into a tombstone or purging it after 180 days) while Device B creates a new `favorite_phrase` in that group offline and pushes it later.

### 4.3 Our Decision & Handling Techniques
- **Soft Reference (`group_id` without Hard FK):** `favorite_phrases.group_id` is indexed by partial composite index `idx_favorite_phrases_group (user_id, group_id) WHERE group_id IS NOT NULL`, with **no database foreign key constraint**. If a referenced group is missing or tombstoned, the client UI renders the phrase under *"Ungrouped"* without ever failing a sync push.
- **All-or-Nothing Batch Atomicity & Intra-Batch Deduplication:**
  - Each push accepts up to **100 records** (max body **256 KB**; larger payloads return `413 SYNC_BATCH_TOO_LARGE`).
  - If a batch contains duplicate record `id`s, the server collapses them to the entry with the highest `(client_updated_at, device_id)` before processing.
  - If any record violates schema validation (`400`) or per-user resource caps (`422 SYNC_LIMIT_EXCEEDED`), the entire transaction rolls back cleanly.
- **Device Ownership Verification:** The `deviceId` in the push payload is verified against `com.sawt.user`'s `devices` table (`403 Forbidden` if the device does not belong to the authenticated user).
- **Per-User Live Record Caps (Checked Inside the Locked Push Transaction):**
  - `phrase_groups`: max **50** live (`deleted_at IS NULL`) rows per user.
  - `favorite_phrases`: max **500** live rows per user.
  - `emergency_contacts`: max **10** live rows per user.
  - Checking the count inside the per-user advisory lock prevents two concurrent requests from racing past the cap.

---

## 5. Tombstone Propagation, 180-Day Retention & Long-Offline Resync

### 5.1 What It Is
In a synchronized database, executing `DELETE FROM favorite_phrases WHERE id = ?` (**hard delete**) destroys all trace that the row ever existed. Any other device that was offline during the delete will never see the deletion in its incremental pull cursor, and will keep displaying the deleted record forever.

Instead, deletions are represented as **Tombstones (Soft Deletes with Sequence Bump)**: the row remains in the table with `deleted_at = now()`, its content fields cleared/nulled, and a brand-new `server_seq` assigned so every other device pulls the deletion event and deletes its local copy.

### 5.2 Problem & Context in Sawt
While tombstones are required to propagate deletes, keeping tombstones forever would cause tables to grow unboundedly and retain metadata of deleted items indefinitely. Conversely, if tombstones are purged after $N$ days and a device stays offline for $> N$ days, it misses the tombstone and could accidentally re-upload ("resurrect") deleted data!

### 5.3 Our Decision & Handling Techniques
1. **Tombstone Creation & Resurrection:**
   - Pushing a record with `"deleted": true` sets `deleted_at = server_now`, clears sensitive payload columns (specifically nulling `name_enc` and `phone_enc` on `emergency_contacts`, enforced by `ck_emergency_contacts_live`), and increments `server_seq`.
   - If another offline device edits the record with a `client_updated_at` **newer** than the tombstone's `client_updated_at`, LWW allows the newer edit to **resurrect** the record (`deleted_at = NULL`).
2. **Batched 180-Day Tombstone Purge (`TombstonePurgeJob`):**
   - Runs daily and deletes rows where `deleted_at < now() - 180 days` in batches of 500 using partial index `idx_<t>_tombstones (deleted_at) WHERE deleted_at IS NOT NULL`.
   - Because live rows have `deleted_at IS NULL`, the partial index contains *only* pending tombstones and stays tiny in RAM.
3. **The 180-Day Long-Offline Full-Resync Rule:**
   - If a device's last completed sync was **more than 180 days ago** (or if the server rejects an expired cursor), the client **must not** blindly push its old state:
     1. Reset all local entity cursors to `0`.
     2. Pull the full authoritative live dataset from the server (`cursor=0`) and reconcile local storage.
     3. Only then push any genuinely pending local outbox edits.

```mermaid
sequenceDiagram
    autonumber
    participant A as Device A
    participant S as Server (PostgreSQL)
    participant B as Device B

    A->>S: Push Phrase P1 (clientUpdatedAt = 10:00, deleted = false)
    S-->>A: APPLIED (server_seq = 10)
    B->>S: Pull (cursor = 0)
    S-->>B: Returns P1 (server_seq = 10, deleted = false)

    Note over A,B: Device B goes offline. Device A deletes P1 at 10:15.
    A->>S: Push Phrase P1 (clientUpdatedAt = 10:15, deleted = true)
    S->>S: Set deleted_at = now(), server_seq = 11 (Tombstone)
    S-->>A: APPLIED (server_seq = 11)

    Note over A,B: Device B reconnects (within 180 days) and pulls from cursor = 10
    B->>S: Pull (cursor = 10)
    S-->>B: Returns P1 Tombstone (server_seq = 11, deleted = true)
    B->>B: Delete P1 from local Room DB & advance cursor to 11
```

---

## 6. Application-Layer Encryption (AES-256-GCM + AAD Binding) for Emergency Contacts

### 6.1 What It Is
**AES-256-GCM (Galois/Counter Mode)** is an **Authenticated Encryption with Associated Data (AEAD)** cipher ([NIST SP 800-38D](https://csrc.nist.gov/pubs/sp/800/38/d/final)). Unlike unauthenticated encryption modes (such as AES-CBC or AES-ECB), AES-GCM provides three security guarantees simultaneously:
1. **Confidentiality:** Plaintext is encrypted using a 256-bit key and a unique 12-byte (96-bit) Initialization Vector (IV / Nonce).
2. **Integrity & Authenticity (16-Byte Auth Tag):** Produces a 128-bit cryptographic authentication tag. Flipping even a single bit of the ciphertext causes decryption to throw `AEADBadTagException`.
3. **Additional Authenticated Data (AAD) Context Binding:** Allows binding unencrypted context bytes (such as `user_id`, `record_id`, and `column_name`) into the authentication tag calculation. If an attacker with database access copies the encrypted `phone_enc` bytes from User A's row into User B's row (or swaps `name_enc` with `phone_enc`), the AAD check fails and decryption is rejected!

### 6.2 Problem & Context in Sawt
`emergency_contacts` stores the names and phone numbers of family members or caregivers who receive emergency SOS alerts (`F7`). Unlike the user's own email (which is needed for login lookup), emergency contacts belong to third parties who never created a Sawt account, and the server never needs to search or filter contacts by SQL `WHERE name = ?`. Storing them in plaintext would expose third-party PII in any database leak.

### 6.3 Our Decision & Handling Techniques
- **Binary Wire Format (`bytea` in `name_enc` & `phone_enc`):**
  $$\text{Stored Bytes} = \underbrace{\text{IV (12 bytes, SecureRandom)}}_{\text{Fresh per write}} \;\Vert\; \text{Ciphertext} \;\Vert\; \underbrace{\text{GCM Auth Tag (16 bytes)}}_{\text{128-bit integrity tag}}$$
- **Strict AAD Row & Column Binding:**
  $$\text{AAD} = \text{UTF8}\big(\texttt{user\_id} \;\Vert\; \texttt{":"} \;\Vert\; \texttt{id} \;\Vert\; \texttt{":"} \;\Vert\; \texttt{column\_name}\big)$$
  - Prevents cross-tenant ciphertext copying (`user_id` mismatch), cross-contact swapping (`id` mismatch), and column swapping (`name_enc` vs. `phone_enc` mismatch).
- **Key Versioning (`enc_key_id`) & Zero-Downtime Rotation:**
  - Keys are injected via environment variables (`sawt.sync.encryption.keys.<version>`) and validated at startup (fail-fast if missing or not 32 bytes).
  - Each row stores `enc_key_id` (`SMALLINT`) identifying which key encrypted it. During key rotation, new writes use the new active `enc_key_id`, while reads transparently decrypt older rows using their recorded `enc_key_id`.
- **Automatic Ciphertext Wipe on Tombstone:**
  - Enforced at the database level by `ck_emergency_contacts_live`: when `deleted_at IS NOT NULL`, both `name_enc` and `phone_enc` **must** be `NULL`.

```mermaid
flowchart LR
    subgraph Encrypt["Encryption on Push (Application Layer)"]
        P["Plaintext<br/>('Mom', '+2010...')"] --> GCM_E["AES-256-GCM Cipher<br/>Key: keys[active_key_id]<br/>IV: 12-byte SecureRandom"]
        AAD1["AAD Context:<br/>user_id : contact_id : column_name"] --> GCM_E
        GCM_E --> Blob["bytea: IV (12B) || Ciphertext || Tag (16B)<br/>+ enc_key_id"]
    end

    subgraph Decrypt["Decryption on Pull / Export"]
        Blob2["bytea from DB<br/>+ enc_key_id"] --> GCM_D["AES-256-GCM Verify & Decrypt<br/>Key: keys[row.enc_key_id]"]
        AAD2["Expected AAD:<br/>jwt.user_id : row.id : column_name"] --> GCM_D
        GCM_D -->|"Tag & AAD Match"| Out["Verified Plaintext"]
        GCM_D -->|"Tampered / Copied to another user"| Err["AEADBadTagException<br/>(Fail Closed!)"]
    end
```

### 6.4 Alternatives Considered & Why Rejected
- **Disk-Level / Cloud Volume Encryption Only (AWS EBS / LUKS):** Only protects against physical theft of hard drives; any SQL injection, leaked DB snapshot, or compromised DB credential still reads full plaintext through PostgreSQL.
- **PostgreSQL `pgcrypto` (`pgp_sym_encrypt` inside SQL):** Sends plaintext and encryption keys over the database wire connection (risking exposure in DB query logs) and lacks clean AAD row/column binding.
- **Client-Side End-to-End Encryption (E2EE) for Contacts:** Used in Phase 5 for conversation history backups (`backups/`), but rejected for emergency contacts because `GET /api/v1/me/export` must assemble a human-readable GDPR JSON export on the server.

### 6.5 References
- [NIST SP 800-38D: Recommendation for Block Cipher Modes of Operation: Galois/Counter Mode (GCM) and GMAC](https://csrc.nist.gov/pubs/sp/800/38/d/final)
- [OWASP Cryptographic Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)

---

## 7. GDPR Data Portability (Streaming Export) & Staged Account Erasure Pipeline

### 7.1 What It Is
Modern data-protection regulations (GDPR Articles 17 & 20, Egyptian Personal Data Protection Law No. 151 of 2020) grant users two fundamental rights:
1. **Right to Data Portability (`GET /api/v1/me/export`):** Receive a structured, machine-readable copy of all personal data held by the service.
2. **Right to Erasure / "Right to be Forgotten" (`DELETE /api/v1/users/me`):** Permanently purge the user's account and personal data across all storage engines, while leaving an non-identifying operational proof that the erasure request was fulfilled.

### 7.2 Problem & Context in Sawt
Because Sawt uses **Vertical Slice Architecture**, `com.sawt.account` must not directly import the package-private JPA repositories of `com.sawt.user`, `com.sawt.auth`, `com.sawt.sync`, or future Phase 5 `com.sawt.backup`. At the same time, account deletion spans multiple resources (cancelling pending outbox emails, revoking sessions, deleting PostgreSQL tables, and in Phase 5 deleting S3/R2 object storage). If step 3 fails halfway through, the system must record the failure and allow safe, idempotent retry.

### 7.3 Our Decision & Handling Techniques

#### A. Open-Closed Cross-Slice SPI (`ExportContributor` & `ErasureStep`)
- `com.sawt.account.spi` defines two Spring interfaces:
  - `ExportContributor`: Implemented by `user`, `sync`, and `audit` slices to contribute their section to the JSON export stream without breaking slice encapsulation.
  - `ErasureStep` (ordered via `@Order`): Each slice/storage layer registers an idempotent deletion step. Adding Phase 5 S3/R2 backup deletion later requires only adding a new `S3BackupErasureStep` bean—zero changes to `ErasureService` (**Open-Closed Principle**).

#### B. Data Export Security (`GET /api/v1/me/export`)
- **Included:** User profile, language preferences, setup progress, registered devices (excluding FCM `push_token`), live synced records (`deleted_at IS NULL`), decrypted emergency contacts, and the user's retained `audit_log` entries.
- **Strictly Excluded:** `password_hash`, `google_sub`, `refresh_tokens`, `one_time_tokens`, `push_token`, `event_outbox`, and deleted tombstones.
- **Response Hardening:** Streamed as `application/json` with `Content-Disposition: attachment` and `Cache-Control: no-store` so shared proxies or browsers never cache exported PII. Records an `EXPORT_REQUESTED` audit event; rate-limited to **3 requests/hour**.

#### C. Staged Account Erasure Pipeline (`DELETE /api/v1/users/me`)
1. **Step-Up Password Re-Authentication:** A stolen or unattended unlocked phone with a valid 15-minute JWT must not be able to permanently destroy the user's account. The endpoint requires the user's current password in the request body (verified via Argon2id).
2. **Independent Erasure Tracking (`erasure_requests` via `REQUIRES_NEW`):**
   - Before touching user data, `ErasureService` opens an independent transaction (`REQUIRES_NEW`) and inserts a row into `erasure_requests` (`user_ref = userId`, `status = IN_PROGRESS`, `steps = {}`).
   - `erasure_requests` intentionally has **no Foreign Key to `users(id)`** and stores zero PII (only the opaque UUID `user_ref`) so it survives after the `users` row is deleted.
3. **Ordered Idempotent Execution Steps:**
   - **Step 1 — Cancel Pending Outbox Emails:** Sets `status = DEAD, payload = NULL` on any `PENDING` `event_outbox` rows for `user_id` (using `V16` partial index `idx_event_outbox_user_id`) so a deleted user never receives a delayed verification/reset email after deletion.
   - **Step 2 — Revoke Active Sessions:** Revokes all `refresh_tokens` for the user.
   - **Step 3 — PostgreSQL Cascade Delete:** Deletes the `users` row. Because `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, and all five Phase 2 synced tables declare `ON DELETE CASCADE`, PostgreSQL atomically purges every dependent row, while `audit_log.user_id` becomes `NULL` (`ON DELETE SET NULL`).
4. **Completion & Failure Recovery:**
   - On success, `erasure_requests` is updated to `status = COMPLETED, completed_at = now()` and an anonymized `ACCOUNT_ERASED` audit event (`user_id = NULL`, `metadata.erasure_request_id`) is committed.
   - If any step throws an exception, `erasure_requests` records `status = FAILED`, `steps` JSON (showing which steps succeeded), and `failure_reason` in an independent transaction so an operator or retry job can resume cleanly.
5. **Post-Deletion JWT Guard:** Because an already-issued Access JWT remains cryptographically valid for up to 15 minutes after deletion, `SyncService` and `/me` endpoints check that the `users` row still exists and return `401 Unauthorized` immediately if the user was erased.

```mermaid
sequenceDiagram
    autonumber
    participant U as User (Client)
    participant A as AccountController / ErasureService
    participant Outbox as OutboxErasureStep (@Order 10)
    participant PGStep as PostgresUserErasureStep (@Order 20)
    participant DB as PostgreSQL

    U->>A: DELETE /api/v1/users/me { password }
    A->>DB: Verify user exists & Argon2id(password) matches
    alt Wrong Password
        A-->>U: 401 Unauthorized
    else Password Verified
        A->>DB: [REQUIRES_NEW] INSERT erasure_requests (user_ref, status = IN_PROGRESS)
        A->>DB: [REQUIRES_NEW] INSERT audit_log (ACCOUNT_ERASE_REQUESTED)

        A->>Outbox: execute(userId)
        Outbox->>DB: Cancel PENDING event_outbox rows & NULL payloads

        A->>PGStep: execute(userId)
        PGStep->>DB: DELETE FROM users WHERE id = userId
        Note right of DB: ON DELETE CASCADE purges:<br/>user_profiles, devices, refresh_tokens,<br/>one_time_tokens, setup_progress,<br/>phrase_groups, favorite_phrases, user_settings,<br/>emergency_config, emergency_contacts.<br/>audit_log.user_id becomes NULL.

        A->>DB: [REQUIRES_NEW] UPDATE erasure_requests SET status = COMPLETED
        A->>DB: [REQUIRES_NEW] INSERT audit_log (ACCOUNT_ERASED, user_id = NULL)
        A-->>U: 204 No Content
    end
```

### 7.4 Alternatives Considered & Why Rejected
- **Soft-Deleting `users` (`deleted_at`) Forever Instead of Hard Cascade Delete:** Violates GDPR Right to Erasure if personal data remains indefinitely in primary tables.
- **Hard-Deleting Everything Without an `erasure_requests` Table:** Leaves zero audit proof if a former user or regulator asks whether an erasure request was completed, and leaves no state to track multi-store cleanup once S3/R2 object storage is added in Phase 5.

---

## 8. End-to-End Multi-Device Convergence & Verification

### 8.1 Client Sync Cycle Order (Push-Then-Pull)
To prevent a device from overwriting its own unpushed local edits during a pull, the mobile sync worker always runs **Push before Pull**:
1. Drain all pending local mutations in `SyncOutbox` via `POST /api/v1/sync/{entity}/push`.
2. Loop `GET /api/v1/sync/{entity}/pull?cursor=` until `hasMore == false`, applying each page and advancing `SyncCursor` in one local Room transaction.

### 8.2 Verification Matrix
All Phase 2 guarantees are verified through automated unit, slice, concurrency, and multi-device tests tracked in [checklist.md](checklist.md):
- **LWW & Clock-Skew Unit Tests:** Lexicographical `(client_updated_at, device_id)` tie-breaker, exact replay idempotency, `+5m` future clamp, `-1y` rejection, and tombstone resurrection.
- **Advisory Lock Concurrency Test:** Parallel push threads for the same user produce strictly ordered `server_seq` visibility with zero skipped records on concurrent pull.
- **AES-256-GCM Security Tests:** Round-trip encryption/decryption, `AEADBadTagException` on 1-bit ciphertext tamper, rejection when swapping `name_enc` and `phone_enc` or copying across `user_id`s (AAD mismatch), and multi-key-version decryption.
- **Erasure Resilience Tests:** Full cascade verification across all 13 V1+V2 user tables, outbox cancellation, post-delete `401` with still-unexpired JWT, and idempotent retry recovery after simulated step failure.

---

## 9. References

- [Kleppmann et al., "Local-First Software: You Own Your Data, in spite of the Cloud"](https://www.inkandswitch.com/local-first/)
- [Martin Kleppmann, *Designing Data-Intensive Applications* (Replication & Conflict Resolution)](https://dataintensive.net/)
- [PostgreSQL Explicit Locking & Advisory Locks](https://www.postgresql.org/docs/current/explicit-locking.html#ADVISORY-LOCKS)
- [PostgreSQL Foreign Key Constraints (`ON DELETE CASCADE` / `SET NULL`)](https://www.postgresql.org/docs/current/ddl-constraints.html#DDL-CONSTRAINTS-FK)
- [NIST SP 800-38D: Galois/Counter Mode (GCM) and GMAC](https://csrc.nist.gov/pubs/sp/800/38/d/final)
- [OWASP Cryptographic Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)
- [OWASP API Security Top 10:2023](https://owasp.org/API-Security/)
- [GDPR Article 17 (Right to Erasure)](https://gdpr-info.eu/art-17-gdpr/) & [Article 20 (Right to Data Portability)](https://gdpr-info.eu/art-20-gdpr/)
