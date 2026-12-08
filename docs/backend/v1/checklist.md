# Backend V1 Checklist

Techniques & Flows: [decisions-and-flows.md](decisions-and-flows.md) · Design & Schema: [design.md](design.md) · Visual: [v1-design.excalidraw](v1-design.excalidraw) · OpenAPI: [contracts/openapi.yml](../../../contracts/openapi.yml)

- [x] **Settle the Phase 1 contract and open decisions**
  - [x] Define request and response JSON.
  - [x] Use `POST /api/v1/auth/signup` consistently in the API contract and project docs.
  - [x] Define validation rules and the error format.
  - [x] Define token lifetimes (access token 15 min / 900 s, refresh token 30 days / 2592000 s).
  - [x] Configure email verification and password-reset tokens to expire after 10 minutes, with the duration set through an environment variable.
  - [x] Require email verification before password-signup users can log in or receive login tokens.
  - [x] Define the onboarding state machine and enforce this order: Connection → Calibration → Emergency Setup → Phone Compatibility.
  - [x] Use Argon2id only for password hashing (no bcrypt fallback).
  - [x] Send verification and password-reset links by email; dev mail capture via Mailpit; production provider pluggable behind interface.
  - [x] Mark Google sign-in as deferred (post-V1); retain schema fields in migration.
  - [x] Enforce zero refresh grace window in V1 (any reuse revokes entire token family).
  - [x] Store onboarding language preferences separately for Arabic audio, sign-language dialect, and interface language.
  - [x] Include `POST /api/v1/auth/resend-verification` and `PATCH /api/v1/me` in scope and contract.

- [x] **Design and migrate the eight Phase 1 tables**
  - [x] Define `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, `audit_log`, and `event_outbox`.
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
    - [ ] Rate-limit login, registration, password-reset, and OTP-verification endpoints _(`signup`, `login`, `refresh`, `forgot-password`, and `resend-verification` are limited in `RateLimitFilter`; `reset-password`, `verify-email`, and future OTP/MFA endpoints are not yet included)_.
    - [ ] Apply limits using both account identifiers and IP addresses _(currently IP-only in `RateLimitFilter`)_.
    - [x] Use temporary throttling (`429` + `Retry-After`) and avoid permanent account lockouts.
    - [ ] Add progressive delays for repeated failures and automated detection of suspicious login patterns _(`LOGIN_FAILED` and `RATE_LIMIT_EXCEEDED` are currently audit-logged only)_.
    - [x] Return generic responses that do not reveal whether an account exists.
    - [ ] Use shared storage such as Redis for rate limiting in distributed deployments _(see Redis-backed Bucket4j item above)_.
  - [x] Implement transactional outbox + RabbitMQ relay in `common.notification` and generic SMTP + Thymeleaf HTML templates (`ar`/`en`) in `common.mail`.
  - [ ] Implement authorization, RBAC, and admin protection _(per `decisions-and-flows.md` §6; admin functionality planned)_:
    - [ ] **Role-Based Access Control (RBAC):** define and enforce roles such as `USER`, `ADMIN`, and `MODERATOR` (DB schema, JWT claims/authorities, and `SecurityConfig`).
    - [ ] **Object-level authorization:** ensure users cannot access another user's resources by changing an object ID _(currently `/api/v1/me` and `/api/v1/users/me/**` derive user identity from JWT `sub`; enforce ownership checks on future ID-addressed resources)_.
    - [ ] **Function-level authorization:** protect administrative operations on the backend (`ADMIN` / `MODERATOR` route & role checks), even if hidden in the Android UI.
    - [ ] **Property-level authorization:** prevent users from modifying protected fields such as roles, account status, or ownership.
    - [x] Use dedicated request DTOs and explicit mapping instead of binding client input directly to persistence entities.
    - [ ] Apply method-level authorization (`@EnableMethodSecurity` / `@PreAuthorize`) to sensitive business operations.

- [x] **Implement the authentication vertical slice (`com.sawt.auth`)**
  - [x] Implement `RefreshToken` and `OneTimeToken` JPA entities and repositories in `com.sawt.auth`.
  - [x] Implement `AuthService` and `TokenService` with atomic rotating opaque refresh tokens (hashed) and revocation.
  - [x] Add `AuthController` exposing signup, login, refresh, logout, email verification, resend verification, forgot-password, and reset-password endpoints with slice DTOs.
  - [ ] Implement Google Sign-In (`POST /api/v1/auth/google`) _(deferred to post-V1; `users.google_sub` and OpenAPI route already exist)_.
  - [ ] Implement Multi-Factor Authentication (`com.sawt.auth`) _(deferred to post-V1: P1/P2 per `decisions-and-flows.md` §3.3 & §13)_:
    - [ ] Support TOTP authenticator applications (`/api/v1/auth/mfa/setup`, `/verify`, `/disable` with encrypted TOTP secrets) and single-use recovery codes _(P1)_.
    - [ ] Require step-up authentication for sensitive operations where appropriate _(P1)_.
    - [ ] Do not issue a fully authenticated access token before all required authentication factors are completed _(P1)_.
    - [ ] Do not treat SMS OTP as the strongest MFA option.
    - [ ] Consider passkeys/WebAuthn for phishing-resistant authentication _(P2)_.
  - [x] Provide a development mail-capture option for email-dependent flows.
  - [x] Define production email delivery.
  - [x] Ensure forgot-password responses do not reveal whether an account exists.
  - [ ] Notify users about important account changes _(per `decisions-and-flows.md` §3.4; `NotificationType` currently only covers `EMAIL_VERIFICATION` and `PASSWORD_RESET`, not post-change alerts such as password reset completed, password/email changes, or MFA/account changes)_.

- [x] **Implement the user & onboarding vertical slice (`com.sawt.user`)**
  - [x] Implement `User`, `UserProfile`, `SetupProgress`, and `Device` JPA entities and repositories in `com.sawt.user`.
  - [x] Implement `UserService` and `OnboardingService` enforcing the 4-step setup progression.
  - [x] Add `UserController` exposing `PATCH /api/v1/me`, `PATCH /api/v1/users/me/onboarding-profile`, and `PATCH /api/v1/users/me/setup-status`.
  - [x] Require authentication, deriving the user from the JWT.
  - [x] Validate profile data and reject skipped or out-of-order setup steps.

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
- **Onboarding State Machine**: Enforced via the `SetupStep` enum state machine (`next()` and `canComplete()`), combined with `GET /api/v1/me` for profile and setup progress retrieval.
- **Rate Limiting & Audit Logging**: In-memory Bucket4j token-bucket rate limiting (`RateLimitFilter` using `ConcurrentHashMap`) protects auth endpoints and emits `429 RATE_LIMITED` responses; `AuditService` records security events to `audit_log` without leaking secrets.
- **JWT Signing**: `JwtService` signs access tokens with asymmetric **RS256** (`sawt.jwt.private-key`, optional `sawt.jwt.previous-public-keys` rotation) and publishes public keys at `GET /.well-known/jwks.json`.
- **CORS (Gap)**: No `CorsConfigurationSource` or `.cors(...)` configuration is currently present in `SecurityConfig`.
- **Google Sign-In (Deferred)**: `POST /api/v1/auth/google` is defined in `contracts/openapi.yml` and backed by `users.google_sub`, but endpoint/service implementation is deferred to post-V1.
- **Multi-Factor Authentication (Deferred)**: TOTP MFA (`/api/v1/auth/mfa/setup`, `/verify`, `/disable`), single-use recovery codes, and step-up authentication are scoped as P1 (Phase 6), and passkeys/WebAuthn as P2 (Phase 8) in `decisions-and-flows.md`; not yet implemented in V1.

## Phase 1 Completion Criteria

Phase 1 is complete when a user can signup, complete the profile and ordered setup, log in, and rotate or revoke refresh tokens—the roadmap’s stated exit criteria.
