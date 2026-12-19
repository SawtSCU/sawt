# Backend V2 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Schema: [design.md](design.md) · Visual: [diagrams.excalidraw](diagrams.excalidraw) · OpenAPI: [contracts/openapi.yml](../../../contracts/openapi.yml)

- [ ] **Settle the Phase 2 contract and architectural decisions**
  - [x] Choose **PowerSync** for download streaming, checkpoints, and new-device bootstrap, paired with a Spring Boot upload connector ([decisions-and-flows.md §3](decisions-and-flows.md#3-powersync-replication-sync-rules--custom-jwtjwks-auth)).
  - [x] Choose single-column `id UUID PRIMARY KEY` (PowerSync-native) with indexed `user_id`, UUIDv4 for collections, and `id = user_id` (`CHECK (id = user_id)`) for singletons ([decisions-and-flows.md §1](decisions-and-flows.md#1-local-first-architecture-with-powersync--user-scoped-uuid-keys)).
  - [x] Choose whole-row LWW `(client_updated_at, device_id)` with idempotent replay and `+5m` clamp / `-1y` rejection ([decisions-and-flows.md §2](decisions-and-flows.md#2-conflict-resolution-whole-row-lww--clock-skew-clamping)).
  - [x] Define atomic upload batch limits (100 ops / 256 KB), soft `group_id` reference, device ownership check, and per-user live record caps ([decisions-and-flows.md §4](decisions-and-flows.md#4-upload-connector-validation-soft-references--resource-caps)).
  - [x] Retain tombstones indefinitely in PostgreSQL for delete-vs-edit LWW protection (no purge job), filter `AND deleted_at IS NULL` in PowerSync Sync Rules, and immediately null `emergency_contacts` `name`/`phone` on tombstone (`ck_emergency_contacts_live`) ([decisions-and-flows.md §5–6](decisions-and-flows.md#5-tombstones-for-delete-vs-edit-lww--indefinite-server-retention)).
  - [x] Keep Phase 1 Spring Security + JWT auth (`com.sawt.auth`) and expose a PowerSync-compatible JWKS/token bridge ([decisions-and-flows.md §3.3](decisions-and-flows.md#33-our-decision--handling-techniques)).
  - [x] Define staged account erasure (`ErasureStep`) with password re-authentication ([decisions-and-flows.md §7](decisions-and-flows.md#7-staged-account-erasure-pipeline)).
  - [ ] Confirm PowerSync Room initialization order (Room schema before PowerSync start) and upload batch format with the mobile team ([decisions-and-flows.md §8.1](decisions-and-flows.md#81-client-sync-lifecycle-android-room--powersync)).
  - [x] Decide Google-only account deletion re-authentication (supported via `googleIdToken` verified by `GoogleIdTokenVerifier`).

- [x] **Design and migrate the Phase 2 tables (`V9`–`V17`)** ([design.md §2](design.md#2-migrations-v9v17)–[§4](design.md#4-detailed-constraints--indexes-specification-phase-2-additions))
  - [x] `V9`–`V13`: `phrase_groups`, `favorite_phrases`, `user_settings`, `emergency_config`, `emergency_contacts` with `id UUID PRIMARY KEY`, `user_id` FK (`ON DELETE CASCADE`), `idx_<t>_user_id`, singleton `CHECK (id = user_id)` constraints, and `ck_emergency_contacts_live`.
  - [x] `V14`: `powersync` PostgreSQL logical replication publication for the five synced tables.
  - [x] `V15`: add `users.status` (`ACTIVE`/`PENDING_DELETION`), `delete_after`, check constraints, and `idx_users_pending_deletion`.
  - [x] `V16`: `erasure_requests` deletion ledger (no FK to `users`, `requested_by`, `delete_after`) with `user_ref`, `uq_erasure_requests_active` (`WHERE status IN ('SCHEDULED','IN_PROGRESS')`), and `idx_erasure_requests_status`.
  - [x] `V17`: nullable `event_outbox.user_id` + partial index `idx_event_outbox_user_id`.
  - [x] Configure PostgreSQL logical replication (`wal_level = logical`, PowerSync publication) and Sync Rules (`WHERE user_id = bucket.user_id AND deleted_at IS NULL`).
  - [x] Verify cascade: deleting a `users` row removes every V1 + V2 user-owned row (both live rows and tombstones).

- [x] **Document the API contract** ([design.md §1](design.md#1-api-endpoints-by-slice))
  - [x] Add `POST /api/v1/sync/upload` (PowerSync upload connector) to `contracts/openapi.yml` (`GET /.well-known/jwks.json` documented).
  - [x] Add `DELETE /api/v1/users/me` (`202` + `deleteAfter`, password or `googleIdToken` body) and `POST /api/v1/auth/cancel-deletion` (`email` + `password`, or `googleIdToken`).
  - [x] Add error codes (`SYNC_ENTITY_NOT_FOUND`, `SYNC_BATCH_TOO_LARGE`, `SYNC_LIMIT_EXCEEDED`, `ACCOUNT_PENDING_DELETION`) and `403`/`409`/`413`/`422`/`429` examples.

- [x] **Build shared kernel additions (`com.sawt.common`)**
  - [x] Extend log/audit redaction to cover contact `name` and `phone`.
  - [x] Add audit events `ACCOUNT_ERASE_REQUESTED`, `ACCOUNT_ERASE_CANCELLED`, `ACCOUNT_ERASED` and localized (`en`/`ar`) email templates for scheduled deletion and final deletion confirmation.
  - [x] Add post-auth per-user rate-limit buckets (keyed by JWT `sub`, separate from IP-based `RateLimitFilter`): upload (60/min), delete (3/hr); rate-limit `/api/v1/auth/cancel-deletion` by IP, and whitelist `/api/v1/users/me` and `/api/v1/auth/cancel-deletion` in `SecurityConfig`.
  - [x] Add `userId` to `NotificationRequested` and populate `event_outbox.user_id` from all V1 notification publishers.
  - [x] Expose asymmetric JWKS endpoint (`/.well-known/jwks.json`) for PowerSync custom JWT authentication.

- [x] **Implement the sync vertical slice (`com.sawt.sync`)**
  - [x] JPA entities and package-private repositories for the five synced tables.
  - [x] `SyncEntityHandler` per entity with validation, resource caps, and DTO mapping.
  - [x] `SyncUploadService`: user/device ownership checks, cross-user `row.user_id == jwtUserId` guard (`403`), whole-row LWW comparator (`+5m` clamp / `-1y` reject), tombstones with immediate PII nulling, and live caps.
  - [x] `SyncController` exposing `POST /api/v1/sync/upload`.
  - [x] Public device-ownership lookup method in `com.sawt.user.UserService`.

- [x] **Implement the account vertical slice (`com.sawt.account`)** ([decisions-and-flows.md §7](decisions-and-flows.md#7-gdpr-data-portability-streaming-export--staged-account-erasure-pipeline))
  - [x] `account.spi`: `ErasureStep` interface.
  - [x] `ErasureService`: step-up password or Google ID token re-auth, mark `users.status = PENDING_DELETION` + `delete_after = now() + 30d`, record `erasure_requests` (`SCHEDULED`, `409` concurrency guard), immediately revoke `refresh_tokens`, cancel pending outbox rows, enqueue scheduled-deletion email, and support `cancelDeletion` during the grace period.
  - [x] `AccountErasurePurgeJob`: batched scheduled worker (`FOR UPDATE SKIP LOCKED LIMIT 50`) for due `PENDING_DELETION` accounts and retryable `FAILED`/stale `IN_PROGRESS` erasures, running ordered `ErasureStep` beans (`OutboxErasureStep @10`, `SessionRevocationErasureStep @20`, `PostgresUserErasureStep @1000` last) and sending the final confirmation email.
  - [x] `AccountController` for schedule delete (`DELETE /api/v1/users/me`) and cancel deletion (`POST /api/v1/auth/cancel-deletion`).
  - [x] Centralized post-auth guard (`ActiveUserFilter`) returning `401` on sync upload, `/api/v1/me*`, and `/api/v1/users/me*` when the user is `PENDING_DELETION` or erased, and `403 ACCOUNT_PENDING_DELETION` on `POST /api/v1/auth/login` and `POST /api/v1/auth/google`.

- [ ] **Verify the Phase 2 exit criteria** ([decisions-and-flows.md §8.2](decisions-and-flows.md#82-verification-matrix))
  - [x] Unit tests: LWW comparator, clock-skew clamp, per-entity validators.
  - [x] Slice tests: DB constraints (`CHECK (id = user_id)`, `ck_emergency_contacts_live`), cascade delete (live + tombstones), cross-user ID probe rejection (`403`), idempotent upload replay, atomic batch rollback.
  - [ ] PowerSync integration test: JWKS auth verification, Sync Rules filtering (`deleted_at IS NULL`), and two-device convergence across Favorites, Phrase Groups, Settings, Emergency Config, and Emergency Contacts (including tombstones and resurrection).
  - [x] Erasure schedules 30-day deletion (`202`), revokes sessions & cancels pending outbox emails immediately, blocks `PENDING_DELETION` JWTs (`401`) and login (`403`), supports cancellation (`200`), rejects duplicates (`409`), hard-deletes all user rows + tombstones via `AccountErasurePurgeJob`, records the `erasure_requests` deletion ledger, sends the final confirmation email, and supports Google-only accounts.

- [ ] **Postponed from Phase 2 (Deferred)**
  - [ ] _(Postponed)_ Migrate `calibration_hints` table (per-armband sEMG `channel_gains[8]`, `channel_offsets[8]`, `quality`, `calibrated_at`).
  - [ ] _(Postponed)_ Implement `calibration-hints` sync handler.

## Phase 2 Completion Criteria

Phase 2 is complete when two devices on one account converge via PowerSync + the Spring Boot upload connector on all five synced entities using whole-row LWW with tombstones, and `DELETE /api/v1/users/me` locks the account for a 30-day grace period (with cancellation via `POST /api/v1/auth/cancel-deletion`) before `AccountErasurePurgeJob` purges all user rows from PostgreSQL, records completion in the `erasure_requests` deletion ledger via an extensible step pipeline, and sends a final confirmation email.
