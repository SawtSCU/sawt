# Backend V2 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Schema: [design.md](design.md) · Visual: [v2-design.excalidraw](v2-design.excalidraw) · OpenAPI: [contracts/openapi.yml](../../../contracts/openapi.yml)

- [ ] **Settle the Phase 2 contract and architectural decisions**
  - [x] Choose **PowerSync** for download streaming, checkpoints, and new-device bootstrap, paired with a Spring Boot upload connector ([decisions-and-flows.md §3](decisions-and-flows.md#3-powersync-replication-sync-rules--custom-jwtjwks-auth)).
  - [x] Choose single-column `id UUID PRIMARY KEY` (PowerSync-native) with indexed `user_id`, UUIDv4 for collections, and `id = user_id` (`CHECK (id = user_id)`) for singletons ([decisions-and-flows.md §1](decisions-and-flows.md#1-local-first-architecture-with-powersync--user-scoped-uuid-keys)).
  - [x] Choose whole-row LWW `(client_updated_at, device_id)` with idempotent replay and `+5m` clamp / `-1y` rejection ([decisions-and-flows.md §2](decisions-and-flows.md#2-conflict-resolution-whole-row-lww--clock-skew-clamping)).
  - [x] Define atomic upload batch limits (100 ops / 256 KB), soft `group_id` reference, device ownership check, and per-user live record caps ([decisions-and-flows.md §4](decisions-and-flows.md#4-upload-connector-validation-soft-references--resource-caps)).
  - [x] Retain tombstones indefinitely in PostgreSQL for delete-vs-edit LWW protection (no purge job), filter `AND deleted_at IS NULL` in PowerSync Sync Rules, and immediately null `emergency_contacts` `name`/`phone` on tombstone (`ck_emergency_contacts_live`) ([decisions-and-flows.md §5–6](decisions-and-flows.md#5-tombstones-for-delete-vs-edit-lww--indefinite-server-retention)).
  - [x] Keep Phase 1 Spring Security + JWT auth (`com.sawt.auth`) and expose a PowerSync-compatible JWKS/token bridge ([decisions-and-flows.md §3.3](decisions-and-flows.md#33-our-decision--handling-techniques)).
  - [x] Define streaming GDPR export (`ExportContributor`) and staged account erasure (`ErasureStep`) with password re-authentication ([decisions-and-flows.md §7](decisions-and-flows.md#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline)).
  - [ ] Confirm PowerSync Room initialization order (Room schema before PowerSync start) and upload batch format with the mobile team ([decisions-and-flows.md §8.1](decisions-and-flows.md#81-client-sync-lifecycle-android-room--powersync)).
  - [ ] Decide Google-only account deletion re-authentication (deferred with Google sign-in).

- [ ] **Design and migrate the Phase 2 tables (`V9`–`V15`)** ([design.md §2](design.md#2-migrations-v9v15)–[§4](design.md#4-detailed-constraints--indexes-specification-phase-2-additions))
  - [ ] `V9`–`V13`: `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts` with `id UUID PRIMARY KEY`, `user_id` FK (`ON DELETE CASCADE`), `idx_<t>_user_id`, singleton `CHECK (id = user_id)` constraints, and `ck_emergency_contacts_live`.
  - [ ] `V14`: `erasure_requests` (no FK to `users`) with status and `user_ref` indexes.
  - [ ] `V15`: nullable `event_outbox.user_id` + partial index `idx_event_outbox_user_id`.
  - [ ] Configure PostgreSQL logical replication (`wal_level = logical`, PowerSync publication) and Sync Rules (`WHERE user_id = bucket.user_id AND deleted_at IS NULL`).
  - [ ] Verify cascade: deleting a `users` row removes every V1 + V2 user-owned row (both live rows and tombstones).

- [ ] **Document the API contract** ([design.md §1](design.md#1-api-endpoints-by-slice))
  - [ ] Add `POST /api/v1/sync/upload` (PowerSync upload connector) and `GET /.well-known/jwks.json` (for PowerSync JWT verification) to `contracts/openapi.yml`.
  - [ ] Add `GET /api/v1/me/export` and `DELETE /api/v1/users/me` (password body).
  - [ ] Add error codes (`SYNC_ENTITY_NOT_FOUND`, `SYNC_BATCH_TOO_LARGE`, `SYNC_LIMIT_EXCEEDED`) and `403`/`413`/`422`/`429` examples.

- [ ] **Build shared kernel additions (`com.sawt.common`)**
  - [ ] Extend log/audit redaction to cover contact `name` and `phone`.
  - [ ] Add audit events `EXPORT_REQUESTED`, `ACCOUNT_ERASE_REQUESTED`, `ACCOUNT_ERASED`.
  - [ ] Add per-user rate-limit buckets: upload (60/min), export (3/hr), delete (3/hr).
  - [ ] Populate `event_outbox.user_id` from V1 notification publishers.
  - [ ] Expose asymmetric JWKS endpoint (`/.well-known/jwks.json`) for PowerSync custom JWT authentication.

- [ ] **Implement the sync vertical slice (`com.sawt.sync`)**
  - [ ] JPA entities and package-private repositories for the five synced tables.
  - [ ] `SyncEntityHandler` per entity with validation, resource caps, and DTO mapping.
  - [ ] `SyncUploadService`: user/device ownership checks, cross-user `row.user_id == jwtUserId` guard (`403`), whole-row LWW comparator (`+5m` clamp / `-1y` reject), tombstones with immediate PII nulling, and live caps.
  - [ ] `SyncController` exposing `POST /api/v1/sync/upload`.
  - [ ] Public device-ownership lookup method in `com.sawt.user.UserService`.

- [ ] **Implement the account vertical slice (`com.sawt.account`)** ([decisions-and-flows.md §7](decisions-and-flows.md#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline))
  - [ ] `account.spi`: `ExportContributor` and `ErasureStep` interfaces.
  - [ ] `ExportService` + contributors from `user`, `sync`, and `audit` slices (`Cache-Control: no-store`).
  - [ ] `ErasureService` with password re-auth, `REQUIRES_NEW` request tracking, and ordered steps (cancel pending outbox, revoke sessions, Postgres cascade delete).
  - [ ] `AccountController` for export (`GET /api/v1/me/export`) and delete (`DELETE /api/v1/users/me`).
  - [ ] Return `401` on sync upload and `/me` calls when the authenticated JWT's user row no longer exists.

- [ ] **Verify the Phase 2 exit criteria** ([decisions-and-flows.md §8.2](decisions-and-flows.md#82-verification-matrix))
  - [ ] Unit tests: LWW comparator, clock-skew clamp, per-entity validators.
  - [ ] Slice tests: DB constraints (`CHECK (id = user_id)`, `ck_emergency_contacts_live`), cascade delete (live + tombstones), cross-user ID probe rejection (`403`), idempotent upload replay, atomic batch rollback.
  - [ ] PowerSync integration test: JWKS auth verification, Sync Rules filtering (`deleted_at IS NULL`), and two-device convergence across Favorites, Phrase Groups, Settings, Emergency Config, and Emergency Contacts (including tombstones and resurrection).
  - [ ] Export returns all permitted account and synced data (including emergency contacts) and zero secrets.
  - [ ] Erasure removes all user rows, cancels pending outbox emails, revokes sessions, records `erasure_requests`, and recovers cleanly on retry after injected step failure.

- [ ] **Postponed from Phase 2 (Deferred)**
  - [ ] _(Postponed)_ Migrate `calibration_hints` table (per-armband sEMG `channel_gains[8]`, `channel_offsets[8]`, `quality`, `calibrated_at`).
  - [ ] _(Postponed)_ Implement `calibration-hints` sync handler and include `calibrationHints` in `GET /api/v1/me/export`.

## Phase 2 Completion Criteria

Phase 2 is complete when two devices on one account converge via PowerSync + the Spring Boot upload connector on all five synced entities using whole-row LWW with tombstones, `GET /api/v1/me/export` returns all account and synced data, and `DELETE /api/v1/users/me` purges all user rows from PostgreSQL, invalidates sessions, and records completion in `erasure_requests` via an extensible step pipeline.
