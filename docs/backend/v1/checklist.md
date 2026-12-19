# Backend V1 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Schema: [design.md](design.md) · Visual: [diagrams.excalidraw](diagrams.excalidraw) · OpenAPI: [contracts/openapi.yml](../../../contracts/openapi.yml)

- [x] **Settle the Phase 1 contract and open decisions**
  - [x] Define request and response JSON.
  - [x] Use `POST /api/v1/auth/signup` consistently in the API contract and project docs.
  - [x] Define validation rules and the error format.
  - [x] Define token lifetimes (access token 15 min / 900 s, refresh token 30 days / 2592000 s).
  - [x] Configure email verification and password-reset tokens to expire after 10 minutes, with the duration set through an environment variable.
  - [x] Require email verification before password-signup users can log in or receive login tokens.
  - [x] Delegate the 4 hardware setup steps (`CONNECTION` → `CALIBRATION` → `EMERGENCY_SETUP` → `PHONE_COMPATIBILITY`) to the Android client; keep account-level language preferences on the backend.
  - [x] Use Argon2id only for password hashing (no bcrypt fallback).
  - [x] Send verification and password-reset links by email; dev mail capture via Mailpit; production provider pluggable behind interface.
  - [x] Mark Google sign-in as deferred (post-V1); retain schema fields in migration.
  - [x] Enforce zero refresh grace window in V1 (any reuse revokes entire token family).
  - [x] Store onboarding language preferences separately for Arabic audio, sign-language dialect, and interface language.
  - [x] Include `POST /api/v1/auth/resend-verification` and `PATCH /api/v1/me` in scope and contract.

- [x] **Design and migrate the eight Phase 1 tables**
  - [x] Define `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `audit_log`, `event_outbox`, and `processed_email_events` (`setup_progress` removed and delegated to mobile).
  - [x] Add IDs, timestamps, uniqueness constraints, indexes, token expiry and revocation fields, and foreign keys.
  - [x] Use migrations as the schema source of truth.

- [x] **Document the API contract**
  - [x] Add the Phase 1 routes and schemas to OpenAPI.
  - [x] Add request examples and error responses.
  - [x] Treat the contract as the mobile team’s integration target.

- [x] **Scaffold `apps/api` with Vertical Slice Architecture**
  - [x] Create a Spring Boot Java service with Spring Web, Spring Security, OAuth2 resource server/JWT support, validation, Spring Data JPA, PostgreSQL, and database migrations.
  - [x] Organize packages by feature slice (`com.sawt.auth`, `com.sawt.user`, `com.sawt.common`) instead of technical layers.
  - [x] Add local configuration and environment-variable-based secrets.
  - [x] Do not commit signing keys or passwords.
  - [x] Keep the existing Taskfile’s build, test, lint, and run commands working.

- [x] **Set up local infrastructure**
  - [x] Add PostgreSQL to the development Docker Compose setup.
  - [x] Configure the API to connect to PostgreSQL.
  - [x] Add a health endpoint and migration-on-startup behavior.
  - [x] Use local HTTP for development.
  - [x] Require HTTPS/TLS 1.3 at the deployment proxy for production.

- [ ] **Build the shared security & infrastructure kernel (`com.sawt.common`)**
  - [x] Implement Spring Security configuration (`SecurityFilterChain`) in `common.security`.
  - [x] Implement Argon2id password hashing and RS256 JWT token handling/validation in `common.security`.
  - [x] Migrate JWT signing from HS256 to asymmetric signing (`RS256`) with `kid` key rotation support and `GET /.well-known/jwks.json` (per `decisions-and-flows.md`).
  - [x] Implement global exception handling (`@ControllerAdvice`) and standardized `ErrorResponse` in `common.exception`.
  - [x] Configure in-memory Bucket4j rate limiting (`RateLimitFilter`) and hardened security audit event logging in `common.audit` (fail-closed auth events, `REQUIRES_NEW` for `LOGIN_FAILED`/`RATE_LIMIT_EXCEEDED`, secret redaction, 90-day retention).
  - [ ] Upgrade rate limiting from in-memory `ConcurrentHashMap` to Redis-backed Bucket4j if deploying multiple API instances.
  - [ ] Brute-force and account-enumeration protection _(per `decisions-and-flows.md` §3.2)_:
    - [ ] Rate-limit login, registration, and password-reset endpoints _(`signup`, `login`, `refresh`, `forgot-password`, and `resend-verification` are limited in `RateLimitFilter`; `reset-password` and `verify-email` are not yet included)_.
    - [ ] Apply limits using both account identifiers and IP addresses _(currently IP-only in `RateLimitFilter`)_.
    - [x] Use temporary throttling (`429` + `Retry-After`) and avoid permanent account lockouts.
    - [ ] Add progressive delays for repeated failures and automated detection of suspicious login patterns _(`LOGIN_FAILED` and `RATE_LIMIT_EXCEEDED` are currently audit-logged only)_.
    - [x] Return generic responses that do not reveal whether an account exists.
    - [ ] Use shared storage such as Redis for rate limiting in distributed deployments _(see Redis-backed Bucket4j item above)_.
  - [x] Implement transactional outbox + RabbitMQ relay in `common.notification` and generic SMTP + Thymeleaf HTML templates (`ar`/`en`) in `common.mail`.

- [x] **Implement the authentication vertical slice (`com.sawt.auth`)**
  - [x] Implement `RefreshToken` and `OneTimeToken` JPA entities and repositories in `com.sawt.auth`.
  - [x] Implement `AuthService` and `TokenService` with atomic rotating opaque refresh tokens (hashed) and revocation.
  - [x] Add `AuthController` exposing signup, login, refresh, logout, email verification, resend verification, forgot-password, and reset-password endpoints with slice DTOs.
  - [x] Implement Google Sign-In (`POST /api/v1/auth/google`) _(mobile OIDC ID token verification via `NimbusGoogleIdTokenVerifier`, `UserService.findOrProvisionGoogleUser`, pre-hijacking protection, and OpenAPI/test coverage)_.
  - [x] Provide a development mail-capture option for email-dependent flows.
  - [x] Define production email delivery.
  - [x] Ensure forgot-password responses do not reveal whether an account exists.
  - [ ] Notify users about important account changes _(per `decisions-and-flows.md` §3.4; `NotificationType` currently only covers `EMAIL_VERIFICATION` and `PASSWORD_RESET`, not post-change alerts such as password reset completed or password/email changes)_.

- [x] **Implement the user & profile vertical slice (`com.sawt.user`)**
  - [x] Implement `User`, `UserProfile`, and `Device` JPA entities and repositories in `com.sawt.user`.
  - [x] Implement `UserService` for user provisioning, profile management, and device registration.
  - [x] Add `UserController` exposing `GET /api/v1/me`, `PATCH /api/v1/me`, and `PATCH /api/v1/users/me/onboarding-profile`.
  - [x] Require authentication, deriving the user from the JWT.
  - [x] Validate profile data (`PATCH /api/v1/me`, `PATCH /api/v1/users/me/onboarding-profile`).

- [x] **Verify the Phase 1 exit criteria**
  - [x] Cover registration and login.
  - [x] Verify password hashing.
  - [x] Verify token refresh, rotation, and revocation.
  - [x] Cover email verification and password recovery.
  - [x] Cover authenticated profile updates (`PATCH /api/v1/me`).
  - [x] Cover valid and invalid setup progression.
  - [x] Verify the end-to-end flow: signup → profile/language → all four setup steps → login on another session → revoke/rotate refresh tokens.

- [x] **Update project docs and task status**
  - [x] Mark checklist items complete only when their behavior is implemented and verified.
  - [x] Record differences between the contract, roadmap, and actual behavior.

## Implementation Notes & Decisions

- **Controller Return Style**: Controllers return DTO records directly (`@ResponseStatus` where non-200) without redundant `ResponseEntity` wrappers.
- **JPA Auditing**: Entity timestamps (`created_at`, `updated_at`) are managed declaratively via Spring Data JPA Auditing (`@CreatedDate`, `@LastModifiedDate`, `@EntityListeners(AuditingEntityListener.class)`).
- **Hardware Setup Delegated to Mobile**: Device- and session-local setup steps (`CONNECTION`, `CALIBRATION`, `EMERGENCY_SETUP`, `PHONE_COMPATIBILITY`) are enforced by the Android client rather than tracked in PostgreSQL (`setup_progress` removed, `V7`–`V15` renumbered to `V6`–`V14`).
- **Rate Limiting & Audit Logging**: In-memory Bucket4j token-bucket rate limiting (`RateLimitFilter` using `ConcurrentHashMap`) protects auth endpoints and emits `429 RATE_LIMITED` responses; `AuditService` records security events to `audit_log` without leaking secrets.
- **JWT Signing**: `JwtService` signs access tokens with asymmetric **RS256** (`sawt.jwt.private-key`, optional `sawt.jwt.previous-public-keys` rotation) and publishes public keys at `GET /.well-known/jwks.json`.
- **CORS (Gap)**: No `CorsConfigurationSource` or `.cors(...)` configuration is currently present in `SecurityConfig`.
- **Google Sign-In (Implemented)**: `POST /api/v1/auth/google` verifies mobile-issued Google OIDC ID tokens locally via JWKS (`NimbusGoogleIdTokenVerifier`), auto-provisions or safely links accounts, and issues Sawt access/refresh token pairs.

## Phase 1 Completion Criteria

Phase 1 is complete when a user can signup, complete the profile and ordered setup, log in, and rotate or revoke refresh tokens—the roadmap’s stated exit criteria.
