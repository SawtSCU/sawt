# Backend V2 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Schema: [design.md](design.md) · Visual: [v2-design.excalidraw](v2-design.excalidraw) · OpenAPI: [contracts/openapi.yml](../../../

- [ ] **Settle the Phase 2 contract and architectural decisions**
  - [x] Choose composite multi-tenant PK `(user_id, id)` and fixed singleton UUID `00000000-0000-0000-0000-000000000001` ([decisions-and-flows.md §1](decisions-and-flows.md#1-local-first-architecture--composite-multi-tenant-keys)).
  - [x] Choose the LWW rule `(client_updated_at, device_id)` with idempotent replay and `+5m` / `-1y` clock-skew bounds ([decisions-and-flows.md §2](decisions-and-flows.md#2-conflict-resolution-last-write-wins-lww--clock-skew-clamping)).
  - [x] Choose global `sync_server_seq` + per-user transactional advisory lock (`pg_advisory_xact_lock`) for safe incremental cursors ([decisions-and-flows.md §3](decisions-and-flows.md#3-monotonic-cursor-pagination-server_seq--per-user-advisory-locks)).
  - [x] Define atomic push batch limits (100 records / 256 KB), pull page limits (200 default / 500 max), soft `group_id` reference, and per-user live record caps ([decisions-and-flows.md §4](decisions-and-flows.md#4-atomic-batch-push-soft-references--resource-caps)).
  - [x] Define tombstone retention (180 days) and the long-offline full-resync rule ([decisions-and-flows.md §5](decisions-and-flows.md#5-tombstone-propagation-180-day-retention--long-offline-resync)).
  - [x] Define application-layer AES-256-GCM encryption with AAD binding (`user_id:id:column_name`) and key versioning for emergency contacts ([decisions-and-flows.md §6](decisions-and-flows.md#6-application-layer-encryption-aes-256-gcm--aad-binding-for-emergency-contacts)).
  - [x] Define streaming GDPR export (`ExportContributor`) and staged account erasure (`ErasureStep`) with password re-authentication ([decisions-and-flows.md §7](decisions-and-flows.md#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline)).
  - [ ] Confirm the 180-day full-resync rule and push-before-pull order with the mobile team ([decisions-and-flows.md §8.1](decisions-and-flows.md#81-client-sync-cycle-order-push-then-pull)).
  - [ ] Decide Google-only account deletion re-authentication (deferred with Google sign-in).

- [ ] **Design and migrate the Phase 2 tables (`V9`–`V16`)** ([design.md §3](design.md#3-flyway-migrations-v9v16)–[§5](design.md#5-detailed-constraints--indexes-specification-phase-2-additions))
  - [ ] `V9`: `sync_server_seq` sequence (`START 1 INCREMENT 1 CACHE 1`).
  - [ ] `V10`–`V14`: `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts` with composite PK `(user_id, id)`, `ON DELETE CASCADE` FK, `uq_<t>_user_seq`, partial tombstone index `idx_<t>_tombstones`, and table check constraints.
  - [ ] `V15`: `erasure_requests` (no FK to `users`) with status and `user_ref` indexes.
  - [ ] `V16`: nullable `event_outbox.user_id` + partial index `idx_event_outbox_user_id`.
  - [ ] Verify cascade: deleting a `users` row removes every V1 + V2 user-owned row.
  - [ ] Verify the pull query uses a single index range scan (`EXPLAIN` on `uq_<t>_user_seq`).

- [ ] **Document the API contract** ([design.md §2](design.md#2-api-endpoints-by-slice))
  - [ ] Add `POST /api/v1/sync/{entity}/push` and `GET /api/v1/sync/{entity}/pull` with the five entity schemas to `contracts/openapi.yml`.
  - [ ] Add `GET /api/v1/me/export` and `DELETE /api/v1/users/me` (password body).
  - [ ] Add error codes (`SYNC_ENTITY_NOT_FOUND`, `SYNC_BATCH_TOO_LARGE`, `SYNC_LIMIT_EXCEEDED`, `SYNC_INVALID_CURSOR`) and `413`/`422`/`429` examples.
  - [ ] Document the 180-day full-resync rule and push-then-pull ordering in the OpenAPI descriptions.

- [ ] **Build shared kernel additions (`com.sawt.common`)**
  - [ ] `EncryptedStringConverter` (AES-256-GCM, 12-byte random IV, AAD row/column binding, `enc_key_id`) in `common.security` with fail-fast startup key validation ([decisions-and-flows.md §6](decisions-and-flows.md#6-application-layer-encryption-aes-256-gcm--aad-binding-for-emergency-contacts)).
  - [ ] Environment-based key config (`sawt.sync.encryption.keys.<version>`); no keys committed.
  - [ ] Extend log/audit redaction to cover contact `name` and `phone`.
  - [ ] Add audit events `EXPORT_REQUESTED`, `ACCOUNT_ERASE_REQUESTED`, `ACCOUNT_ERASED`.
  - [ ] Add per-user rate-limit buckets: push (60/min), pull (120/min), export (3/hr), delete (3/hr).
  - [ ] Populate `event_outbox.user_id` from V1 notification publishers.

- [ ] **Implement the sync vertical slice (`com.sawt.sync`)**
  - [ ] JPA entities and package-private repositories for the five synced tables.
  - [ ] `SyncEntityHandler` per entity with validation, resource caps, and DTO mapping.
  - [ ] `SyncService`: per-user `pg_advisory_xact_lock`, user/device ownership checks, LWW comparator, tombstones, `server_seq` assignment, and caps.
  - [ ] `SyncController` exposing push and pull endpoints.
  - [ ] `TombstonePurgeJob` (batched 500 rows/tx, daily 180-day cutoff).
  - [ ] Public device-ownership lookup method in `com.sawt.user.UserService`.

- [ ] **Implement the account vertical slice (`com.sawt.account`)** ([decisions-and-flows.md §7](decisions-and-flows.md#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline))
  - [ ] `account.spi`: `ExportContributor` and `ErasureStep` interfaces.
  - [ ] `ExportService` + contributors from `user`, `sync`, and `audit` slices (`Cache-Control: no-store`).
  - [ ] `ErasureService` with password re-auth, `REQUIRES_NEW` request tracking, and ordered steps (cancel pending outbox, revoke sessions, Postgres cascade delete).
  - [ ] `AccountController` for export (`GET /api/v1/me/export`) and delete (`DELETE /api/v1/users/me`).
  - [ ] Return `401` on sync and `/me` calls when the authenticated JWT's user row no longer exists.

- [ ] **Verify the Phase 2 exit criteria** ([decisions-and-flows.md §8.2](decisions-and-flows.md#82-verification-matrix))
  - [ ] Unit tests: LWW comparator, clock-skew clamp, AES-256-GCM + AAD tamper rejection, per-entity validators.
  - [ ] Slice tests: DB constraints, cascade delete, cross-user isolation, idempotent push replay, atomic batch rollback.
  - [ ] Concurrency test: zero skipped rows under parallel pushes for the same user.
  - [ ] Two-device convergence test across Favorites, Phrase Groups, Settings, Emergency Config, and Emergency Contacts (including tombstones and resurrection).
  - [ ] Export returns all permitted account and synced data (with decrypted contacts) and zero secrets.
  - [ ] Erasure removes all user rows, cancels pending outbox emails, revokes sessions, records `erasure_requests`, and recovers cleanly on retry after injected step failure.

- [ ] **Postponed from Phase 2 (Deferred)**
  - [ ] _(Postponed)_ Migrate `calibration_hints` table (per-armband sEMG `channel_gains[8]`, `channel_offsets[8]`, `quality`, `calibrated_at`).
  - [ ] _(Postponed)_ Implement `calibration-hints` sync handler and include `calibrationHints` in `GET /api/v1/me/export`.

## Phase 2 Completion Criteria

Phase 2 is complete when two devices on one account converge on all five synced entities using LWW with propagated tombstones, `GET /api/v1/me/export` returns all account and synced data, and `DELETE /api/v1/users/me` purges all user rows from PostgreSQL, invalidates sessions, and records completion in `erasure_requests` via an extensible step pipeline.
