# Backend V1: Security Decisions and Flows

This document organizes the security baseline and token/session flows for Sawt's Spring Boot backend and Kotlin Android client. It covers AuthService responsibilities and backend authorization requirements. The implementation scope and contract are tracked in the [V1 checklist](checklist.md) and [backend roadmap](../backend-roadmap.md).

## Contents

- [Backend V1: Security Decisions and Flows](#backend-v1-security-decisions-and-flows)
  - [Contents](#contents)
  - [1. Scope and security standards](#1-scope-and-security-standards)
  - [2. Core security principles](#2-core-security-principles)
  - [3. Identity, credentials, and account lifecycle](#3-identity-credentials-and-account-lifecycle)
    - [3.1 Password and credential protection](#31-password-and-credential-protection)
    - [3.2 Brute-force and account-enumeration protection](#32-brute-force-and-account-enumeration-protection)
    - [3.3 Multi-factor authentication](#33-multi-factor-authentication)
    - [3.4 Account recovery and lifecycle](#34-account-recovery-and-lifecycle)
  - [4. Token and session architecture](#4-token-and-session-architecture)
    - [4.1 Recommended backend baseline](#41-recommended-backend-baseline)
    - [4.2 Token lifetimes and secure storage considerations](#42-token-lifetimes-and-secure-storage-considerations)
    - [4.3 Rotation risks and design constraints](#43-rotation-risks-and-design-constraints)
  - [5. Authentication and refresh flows](#5-authentication-and-refresh-flows)
    - [5.1 Login and token issuance](#51-login-and-token-issuance)
    - [5.2 Refresh, reuse detection, and request replay](#52-refresh-reuse-detection-and-request-replay)
    - [5.3 Logout and revocation](#53-logout-and-revocation)
  - [6. Authorization requirements](#6-authorization-requirements)
  - [7. Spring Security configuration](#7-spring-security-configuration)
  - [8. Android token handling](#8-android-token-handling)
    - [8.1 Secure storage](#81-secure-storage)
    - [8.2 Connectivity and logout behavior](#82-connectivity-and-logout-behavior)
  - [9. AuthService vertical slice structure](#9-authservice-vertical-slice-structure)
    - [Package layout for V1](#package-layout-for-v1)
    - [Architectural rules for V1 slices](#architectural-rules-for-v1-slices)
  - [10. Suggested API endpoints](#10-suggested-api-endpoints)
  - [11. Suggested data model](#11-suggested-data-model)
  - [12. Auditing and failure handling](#12-auditing-and-failure-handling)
    - [12.1 Decision: audit policy (fail-closed)](#121-decision-audit-policy-fail-closed)
    - [12.2 Decision: email delivery (events, transactional outbox, RabbitMQ)](#122-decision-email-delivery-events-transactional-outbox-rabbitmq)
  - [13. Implementation roadmap](#13-implementation-roadmap)
  - [14. Testing and references](#14-testing-and-references)
    - [14.1 Security testing](#141-security-testing)
    - [14.2 Recommended technology choices](#142-recommended-technology-choices)
    - [14.3 Official references](#143-official-references)
  - [Core design principle](#core-design-principle)

## 1. Scope and security standards

The AuthService manages identity, credentials, authentication, sessions, account recovery, and security events. Authorization must also be enforced across the rest of the backend.

Use these standards as the security baseline:

- **OWASP Top 10:2025** — web application security risks.
- **OWASP API Security Top 10:2023** — API-specific authentication and authorization risks.
- **OWASP MASVS** — Android/mobile application security requirements.

## 2. Core security principles

- Enforce security on the backend, including authorization, regardless of what the Android UI exposes.
- Fail closed: invalid or unknown authentication/authorization state must never grant access.
- Use HTTPS and normal certificate validation in production.
- Never log passwords, access tokens, refresh tokens, OTP values, recovery codes, or private keys.

## 3. Identity, credentials, and account lifecycle

### 3.1 Password and credential protection

- Store passwords using a strong, adaptive password-hashing algorithm: **Argon2id only** (no bcrypt fallback in V1).
- Use a unique salt for every password and tune hashing parameters for the deployment environment.
- Never store plaintext passwords or reversibly encrypted passwords.

### 3.2 Brute-force and account-enumeration protection

- Rate-limit login, registration, password-reset, and OTP-verification endpoints.
- Apply limits using account identifiers and IP addresses.
- Use progressive delays or temporary throttling.
- Detect repeated failures and suspicious login patterns.
- Return generic responses that do not reveal whether an account exists.
- Avoid permanent account lockouts that attackers could abuse for denial of service.
- Use shared storage such as Redis for rate limiting in distributed deployments.

### 3.3 Multi-factor authentication

- Support TOTP authenticator applications and single-use recovery codes.
- Require step-up authentication for sensitive operations where appropriate.
- Consider passkeys/WebAuthn for phishing-resistant authentication.
- Do not treat SMS OTP as the strongest MFA option.
- Do not issue a fully authenticated access token before all required authentication factors are completed.

### 3.4 Account recovery and lifecycle

- Use cryptographically random, short-lived, single-use verification and password-reset tokens.
- Store token hashes rather than raw tokens.
- Rate-limit recovery requests and use generic responses.
- Revoke existing sessions after a successful password reset when appropriate.
- Notify users about important account changes.
- Require appropriate re-authentication for sensitive changes.
- Revoke sessions when an account is disabled or deleted.

## 4. Token and session architecture

### 4.1 Recommended backend baseline

- **Access token:** short-lived signed JWT, strictly 15 minutes (`900s`).
- **Refresh token:** opaque, cryptographically random token with 30-day lifetime (`2592000s`).
- Rotate refresh tokens every time they are used.
- Store only refresh-token hashes on the server.
- Track token families or session relationships to detect refresh-token reuse.
- Revoke the affected token family/session when reuse indicates possible theft.
- Zero grace window in V1: any attempt to reuse an already-rotated or revoked refresh token immediately invalidates the entire token family.
- Support current-session logout, logout from all devices, and individual device/session revocation.
- Validate JWT signature, allowed algorithm, issuer, audience, expiration, and not-before claims.
- Keep signing keys outside source control and support key rotation.

Access tokens are often validated statelessly, so a short lifespan limits the damage window if one is stolen. Family revocation happens at the authorization server; APIs validating JWTs offline may continue accepting an already-issued access token until it expires.

### 4.2 Token lifetimes and secure storage considerations

General guidance gives access tokens a short lifetime (for example, 15–30 minutes) and refresh tokens a longer lifetime (for example, 7–30 days), with strict rotation and an absolute maximum expiry. The backend baseline above proposes 5–15 minutes for access tokens; final lifetimes are a V1 contract decision.

Storage depends on the client:

- **Web applications:** do not store tokens in `localStorage`, which is highly vulnerable to XSS. A common option is an `HttpOnly`, `Secure`, `SameSite=Strict` cookie for refresh tokens.
- **Native mobile and desktop applications:** use platform-specific secure storage, such as Keychain on iOS, Android Keystore-backed storage on Android, or Credential Locker on Windows.

Web cookie practices do not apply directly to the native Android client; see [Android token handling](#8-android-token-handling).

### 4.3 Rotation risks and design constraints

Refresh-token rotation treats theft as a possibility and makes each token single-use:

1. At login, the authorization server issues an access token and refresh token associated with a unique `family_id`.
2. When the access token expires, the client exchanges the refresh token. The server invalidates it and issues a new access token and refresh token in the same family.
3. If an already-used refresh token is presented again, the server detects reuse.
4. On suspected reuse, revoke the entire token family and require authentication again (including MFA when required).

Account for these edge cases:

- **Race conditions and false positives:** concurrent requests may try to refresh with the same token. Without coordination or a carefully designed short grace window (for example, 5–30 seconds), the server may treat legitimate concurrency as replay. Mobile clients should serialize refresh attempts and queue failed requests.
- **Offline validation gap:** family revocation does not immediately invalidate offline-validated JWTs; their remaining lifetime is the exposure window.
- **Attacker's head start:** an attacker who uses a stolen refresh token first may rotate it and retain access until the legitimate client presents the now-invalid token and reuse is detected.

Use transactions and concurrency controls for refresh-token rotation. Any grace-window policy must be designed consistently with single-use semantics and reuse detection.

## 5. Authentication and refresh flows

### 5.1 Login and token issuance

The server authenticates the user and completes all required factors before issuing a fully authenticated token pair. Each refresh token belongs to a session/family and is stored server-side only as a hash.

For native mobile clients, return both tokens in the JSON response body. The client sends the access token on subsequent requests using `Authorization: Bearer <token>`.

Example response shape:

```json
{
  "user_id": "123",
  "access_token": "<signed-access-token>",
  "refresh_token": "<opaque-refresh-token>"
}
```

### 5.2 Refresh, reuse detection, and request replay

The Android client uses a network authenticator/interceptor (for example, OkHttp `Authenticator`) to coordinate refresh:

1. A request using the in-memory access token receives `401 Unauthorized` because the token expired.
2. The client pauses affected requests and ensures concurrent failures share one refresh attempt.
3. It reads the refresh token from secure storage and submits it to the refresh endpoint.
4. On success, it replaces the access token in memory, replaces the refresh token in secure storage, and replays queued requests.

If refresh fails because the session is invalid or expired, clear local credentials and require sign-in. A network timeout is not evidence that the session expired; retain the tokens and allow retry when connectivity returns.

### 5.3 Logout and revocation

Deleting a refresh token from device storage only removes the local copy. For logout, the client first calls the server revocation endpoint to invalidate the session/token family, then deletes the local tokens. Support current-session, all-session, and individual-device revocation.

## 6. Authorization requirements

Authentication establishes identity; authorization determines what that identity may do.

- **Role-Based Access Control (RBAC):** roles such as USER, ADMIN, and MODERATOR.
- **Object-level authorization:** users must not access another user's resources by changing an object ID.
- **Function-level authorization:** administrative operations must be protected on the backend, even if hidden in the Android UI.
- **Property-level authorization:** prevent users from modifying protected fields such as roles, account status, or ownership.
- Use dedicated request DTOs and explicit mapping instead of binding client input directly to persistence entities.
- Apply method-level authorization to sensitive business operations.

Pay particular attention to OWASP API risks involving broken object-level, object-property-level, and function-level authorization.

## 7. Spring Security configuration

Configure Spring Security for:

- `SecurityFilterChain` request security pipeline.
- Authentication providers and user-details loading.
- OAuth2 Resource Server support for JWT validation.
- Request-level and method-level authorization.
- Secure authentication and access-denied error handling.
- Stateless request handling when using bearer-token authentication.
- Explicit CORS policy if browser clients need access.
- Security headers and HTTPS enforcement.

Client-specific considerations:

- CORS is a browser security mechanism; native Android HTTP clients are not governed by browser CORS enforcement.
- CSRF protection is especially important when credentials are automatically attached by browsers, such as authentication cookies.
- Do not disable CSRF without assessing the actual credential transport and browser use cases.
- HTTPS is mandatory. Never accept invalid TLS certificates in production.

## 8. Android token handling

### 8.1 Secure storage

Do not store tokens in plaintext preferences, files, databases, or logs. Rooted/jailbroken devices increase exposure risk, so use OS-backed protection.

- Keep the short-lived access token in application memory only. It is cleared when the app process exits.
- Store the refresh token using Android Keystore-backed encryption.
- Historically, developers used `EncryptedSharedPreferences`; as of mid-2025, `androidx.security.crypto` was officially deprecated. Current options include using Android Keystore directly or persisting ciphertext with Jetpack DataStore and Tink.
- Do not store the user's password on the Android device to maintain login state; use refresh-token rotation.
- Use AndroidX `BiometricPrompt` to unlock a locally protected credential or key. Biometrics do not replace backend authentication.
- Use HTTPS and normal certificate validation. Never use a permissive trust manager that accepts every certificate.
- Review exported components, intents, and deep links for authentication bypasses.
- Prevent secrets from leaking through logs, analytics, crash reports, clipboard, screenshots, and notifications.
- Evaluate certificate pinning against the threat model and certificate-rotation requirements; it is not automatically necessary for every app.

For cross-platform frameworks, use libraries that wrap native secure APIs, such as `react-native-keychain`, `expo-secure-store`, or `flutter_secure_storage`.

### 8.2 Connectivity and logout behavior

- Network errors are not expirations. Do not clear tokens when a refresh attempt fails due to connectivity or timeout.
- On confirmed invalid/expired refresh credentials, revoke as appropriate and remove local credentials.
- On logout, call the server revocation endpoint before deleting local copies when network access is available.

## 9. AuthService vertical slice structure

In accordance with Sawt's **Vertical Slice Architecture**, the authentication and identity components are organized by functional domain slices rather than horizontal technical layers. Each slice houses its controllers, business logic, entities, repositories, and DTOs together.

### Package layout for V1

```plain
com.sawt/
├── common/                             # Cross-cutting shared infrastructure
│   ├── config/                         # SecurityConfig, CorsConfig, RedisConfig, JpaConfig, SchedulingConfig
│   ├── security/                       # JwtAuthenticationFilter, JwtTokenProvider, UserPrincipal
│   ├── exception/                      # GlobalExceptionHandler (@ControllerAdvice), ErrorResponse
│   ├── audit/                          # AuditService, AuditRetentionJob, RequestContextProvider, AuditLog
│   ├── notification/                   # NotificationRequested, OutboxEventListener, OutboxRelay, OutboxCleanupJob, RabbitTopologyConfig
│   └── mail/                           # MailSender, SmtpMailSender, MailTemplateRenderer, EmailNotificationConsumer
│
├── auth/                               # Vertical slice: Authentication & Token Lifecycle
│   ├── AuthController.java             # Endpoints: signup, login, google, refresh, logout, password reset
│   ├── AuthService.java                # Authentication orchestration & credential verification
│   ├── TokenService.java               # Refresh token family rotation, hashing, revocation
│   ├── PasswordResetService.java       # One-time reset tokens & password update
│   ├── EmailVerificationService.java   # Email token generation & validation
│   ├── RefreshToken.java               # JPA Entity: family_id, token_hash, expires_at, revoked_at
│   ├── OneTimeToken.java               # JPA Entity: email verification & password reset tokens
│   ├── RefreshTokenRepository.java     # Spring Data JPA
│   ├── OneTimeTokenRepository.java     # Spring Data JPA
│   └── dto/                            # SignupRequest, LoginRequest, AuthTokensResponse, etc.
│
└── user/                               # Vertical slice: User Identity & Onboarding
    ├── UserController.java             # Endpoints: /api/v1/users/me/*
    ├── UserService.java                # User lookups, profile retrieval
    ├── OnboardingService.java          # 4-stage setup validation and progress transitions
    ├── User.java                       # Root User entity (email, password_hash, status)
    ├── UserProfile.java                # Profile entity (name, language, phone)
    ├── SetupProgress.java              # Setup status entity (stage, is_completed)
    ├── Device.java                     # Registered devices entity (device_id, push_token)
    ├── UserRepository.java             # Spring Data JPA
    ├── SetupProgressRepository.java    # Spring Data JPA
    ├── DeviceRepository.java           # Spring Data JPA
    └── dto/                            # OnboardingProfileRequest, SetupStatusRequest, etc.
```

### Architectural rules for V1 slices

1. **No horizontal layers across the root**: Do not create root `controllers`, `services`, or `repositories` packages.
2. **Encapsulation**: `auth` manages credential verification and token persistence (`RefreshToken`); `user` manages identity, user profiles, and onboarding progression.
3. **Slice communication**: When `auth` needs to load or register a user, it interacts with `user` via `UserService` or a dedicated interface, not by accessing `UserRepository` or modifying user entities directly.
4. **Shared concerns**: `common` handles technical infrastructure (Spring Security filter chain, JWT signature validation, global error handling). Features depend on `common`, but `common` never depends on feature slices.

## 10. Suggested API endpoints

All Phase 1 endpoints are rooted at `/api/v1`.

| Method | Endpoint                              | Slice  | Purpose                                      | Phase / Status      |
| ------ | ------------------------------------- | ------ | -------------------------------------------- | ------------------- |
| POST   | `/api/v1/auth/signup`                 | `auth` | Register an account (anti-enumeration)       | Phase 1             |
| POST   | `/api/v1/auth/login`                  | `auth` | Authenticate & issue token pair              | Phase 1             |
| POST   | `/api/v1/auth/refresh`                | `auth` | Rotate refresh token (atomic family check)   | Phase 1             |
| POST   | `/api/v1/auth/logout`                 | `auth` | Revoke current session or all devices        | Phase 1             |
| POST   | `/api/v1/auth/verify-email`           | `auth` | Verify email using 10m one-time token        | Phase 1             |
| POST   | `/api/v1/auth/resend-verification`    | `auth` | Resend verification (anti-enumeration)       | Phase 1             |
| POST   | `/api/v1/auth/forgot-password`        | `auth` | Request password reset (anti-enumeration)    | Phase 1             |
| POST   | `/api/v1/auth/reset-password`         | `auth` | Reset password, revoke sessions & auto-login | Phase 1             |
| POST   | `/api/v1/auth/google`                 | `auth` | Google OAuth2 login & auto-provisioning      | Postponed (post-V1) |
| PATCH  | `/api/v1/me`                          | `user` | Update personal profile (name, picture)      | Phase 1             |
| PATCH  | `/api/v1/users/me/onboarding-profile` | `user` | Set/update language & dialect preferences    | Phase 1             |
| PATCH  | `/api/v1/users/me/setup-status`       | `user` | Advance onboarding step (sequential check)   | Phase 1             |
| POST   | `/api/v1/auth/change-password`        | `auth` | Change password authenticated                | Future Phase        |
| POST   | `/api/v1/auth/mfa/setup`              | `auth` | Start TOTP MFA setup                         | Future Phase (P1)   |
| POST   | `/api/v1/auth/mfa/verify`             | `auth` | Verify TOTP MFA                              | Future Phase (P1)   |
| POST   | `/api/v1/auth/mfa/disable`            | `auth` | Disable TOTP MFA                             | Future Phase (P1)   |
| GET    | `/api/v1/auth/sessions`               | `auth` | List active device sessions                  | Future Phase        |
| DELETE | `/api/v1/auth/sessions/{id}`          | `auth` | Revoke specific session                      | Future Phase        |

## 11. Suggested data model

| Entity             | Important fields                                                     |
| ------------------ | -------------------------------------------------------------------- |
| User               | `id`, `email`, `passwordHash`, `enabled`, `emailVerified`            |
| Role               | `id`, `name`                                                         |
| UserRole           | `userId`, `roleId`                                                   |
| RefreshToken       | `id`, `tokenHash`, `familyId`, `expiresAt`, `revokedAt`              |
| UserSession        | `id`, `userId`, `deviceName`, `createdAt`, `lastUsedAt`, `revokedAt` |
| MfaCredential      | `id`, `userId`, `secretEncrypted`, `enabled`                         |
| RecoveryCode       | `id`, `userId`, `codeHash`, `usedAt`                                 |
| VerificationToken  | `id`, `userId`, `tokenHash`, `expiresAt`, `usedAt`                   |
| PasswordResetToken | `id`, `userId`, `tokenHash`, `expiresAt`, `usedAt`                   |
| SecurityAuditLog   | `id`, `userId`, `eventType`, `timestamp`, `metadata`                 |

Design considerations:

- Enforce unique constraints on emails and token hashes.
- Hash refresh tokens, recovery codes, and single-use verification/reset tokens.
- Encrypt TOTP secrets because they must be retrieved for verification.
- Use transactions and concurrency controls for refresh-token rotation.
- Ensure reset and verification tokens can only be consumed once.
- Keep audit records protected from unauthorized modification.

## 12. Auditing and failure handling

Record security-relevant events, including:

- Successful and failed login attempts.
- Password changes and resets.
- MFA enrollment and removal.
- Refresh-token reuse.
- Session creation and revocation.
- Account status and permission changes.
- Rate-limit and suspicious-activity events.

Never log passwords, access tokens, refresh tokens, OTP values, recovery codes, or private keys.

Fail securely:

- Invalid, expired, or incorrectly signed tokens must be rejected.
- Unknown authorization state must deny access.
- Database or security-dependency failures must never grant access.
- Redis failures must not silently bypass security controls.
- Email delivery failure must not mark an address as verified.
- MFA failure must not produce a fully authenticated session.

Use structured logs, monitoring, and alerts. Prometheus and Grafana can support operational visibility, but security events should also be retained in an appropriate audit system.

### 12.1 Decision: audit policy (fail-closed)

| Decision | Choice | Rationale |
| --- | --- | --- |
| Declarative AOP auditing | Service methods use `@Audited` + `AuditAspect` + thread-local `AuditContext`, with `@EnableTransactionManagement(order = LOWEST_PRECEDENCE - 10)` so `AuditAspect` (`LOWEST_PRECEDENCE`) runs **inside** `@Transactional`. | Centralizes audit cross-cutting concerns while keeping fail-closed transaction semantics; `AuditService` remains available for non-AOP boundaries like `RateLimitFilter`. |
| Failure policy for auth events | **Fail-closed.** The audit row is written in the same transaction as the action (`AuditService.log`). | A signup, login, or reset must never succeed without an audit record. The cost is that an audit or database failure can block the action. |
| `LOGIN_FAILED`, `RATE_LIMIT_EXCEEDED` | Written in their own transaction (`AuditService.logIndependent`, `REQUIRES_NEW`). | These rows must survive a rollback of the surrounding request. They no longer depend on `noRollbackFor`. |
| Metadata serialization errors | Never throw. Fall back to `{"_error":"metadata_unserializable"}`. | A bad metadata map must not break the business action. |
| Metadata redaction | Metadata is normalized first and recursively redacted across nested maps/lists for keys matching `password`, `token`, `secret`, `authorization`, `cookie`, `credential`, `otp`, `api[_-]?key`, or `hash` (case-insensitive) with `"[REDACTED]"`. | Enforced centrally in `AuditService` across arbitrary nested structures. |
| Client context | `RequestContextProvider` captures `User-Agent` (capped at 512 chars) and client IP; `X-Forwarded-For` is trusted only when `sawt.audit.trust-forwarded-for=true`. | Prevents spoofing of the audit trail and bounds header length. |
| Retention | `AuditRetentionJob` runs daily (`0 30 3 * * *`) in batches of 500 to purge rows older than **90 days** (`sawt.audit.retention-days`). | Bounded table growth without long-running delete locks. |
| `clearAll()` | Moved to a test-only helper (`AuditTestSupport`). | Keeps destructive operations out of production code. |

### 12.2 Decision: email delivery (events, transactional outbox, RabbitMQ)

**Problem.** Emails were sent synchronously inside `@Transactional` methods, and `@Async` had no effect because `@EnableAsync` was missing. This allowed mail for rolled-back transactions, blocked requests on SMTP, and lost mail on failure. The implementation was also tied to Mailpit.

**High-level concepts.**

- **Transactional Outbox Pattern:** A service cannot atomically commit a PostgreSQL transaction and publish to a message broker without two-phase commit (2PC). With the outbox pattern, the service writes the event to an `event_outbox` table inside the **same** database transaction as the business change; a separate relay polls committed rows and publishes them to the broker. If the transaction rolls back, nothing is ever sent; if the broker is temporarily unavailable, the event remains safely persisted in PostgreSQL until retried.
- **Purpose of RabbitMQ:** RabbitMQ decouples HTTP request handling from slow or flaky SMTP servers, buffers traffic spikes, provides durable queues with automatic retries and a Dead-Letter Queue (DLQ) for failed deliveries, and lets notification delivery be extracted into a standalone microservice later without changing the API's producer code.

**Decisions & implemented components.**

| Area | Choice |
| --- | --- |
| Producer API | Slices (e.g., `AuthService`) publish a Spring event, `NotificationRequested` (`EMAIL_VERIFICATION`, `PASSWORD_RESET`). Legacy `EmailService` / `MailpitEmailService` were removed. |
| Atomicity | **Transactional outbox** ([pattern](https://microservices.io/patterns/data/transactional-outbox.html)). `OutboxEventListener` (`@TransactionalEventListener(phase = BEFORE_COMMIT)`) persists an `OutboxEntry` (`PENDING`) to `event_outbox` (Flyway `V8__create_event_outbox_table.sql`, indexed on `(status, next_attempt_at)`). |
| Relay & Cleanup | `OutboxRelay` polls every `5s` (`sawt.notification.relay-interval`, batch `20`) using `SELECT … FOR UPDATE SKIP LOCKED`, publishes via `RabbitNotificationPublisher` with publisher confirms, retries with exponential backoff (`30s` to `1800s`), marks rows `DEAD` after `6` attempts (`sawt.notification.max-attempts`), and emits `notification.outbox.sent` / `notification.outbox.failed` Micrometer counters. `OutboxCleanupJob` runs hourly (`0 0 * * * *`) to purge `SENT` rows older than 7 days and `DEAD` rows older than 24 hours. |
| Broker & Topology | **RabbitMQ** (`rabbitmq:4-management-alpine` in `infra/docker-compose.yaml` and `Taskfile.yml`). `RabbitTopologyConfig` declares topic exchange `sawt.notifications`, durable queue `notifications.email` bound to `email.*`, and fanout DLX `sawt.notifications.dlx` routing failed messages to `notifications.email.dlq`. |
| Delivery semantics | At-least-once. `EmailNotificationConsumer` deduplicates `eventId` in memory (10-minute TTL, capped at 2048 entries). |
| Consumer | `EmailNotificationConsumer` runs inside `apps/api` for now (disabled via `sawt.notification.consumer-enabled=false` / `NOTIFICATION_CONSUMER_ENABLED=false` when extracted). Non-retryable `MailDeliveryException` throws `AmqpRejectAndDontRequeueException` to route directly to the DLQ. |
| Email sending | Generic `MailSender` port with `SmtpMailSender` configured via `spring.mail.*` and `sawt.mail.from` (Mailpit is only the dev default). |
| Templates | Localized Thymeleaf HTML and plain-text templates (`ar` and `en`, with `en` fallback) rendered by `MailTemplateRenderer`. |
| Event contract | Versioned (`schemaVersion: 1`) JSON schema at `contracts/events/notification-requested.v1.json`. |
| Tests | Unit and slice tests stub `NotificationPublisher` / `MailSender`, plus a Testcontainers RabbitMQ integration test (`NotificationFlowIT`, skipped when Docker is unavailable). |

**Flow.**

```mermaid
sequenceDiagram
    participant A as AuthService
    participant DB as PostgreSQL
    participant R as OutboxRelay
    participant MQ as RabbitMQ
    participant C as EmailNotificationConsumer
    participant S as SMTP
    A->>DB: business change plus event_outbox row (one transaction)
    R->>DB: poll PENDING rows (SKIP LOCKED)
    R->>MQ: publish and wait for confirm
    R->>DB: mark SENT (retry with backoff, DEAD after max attempts)
    MQ->>C: deliver
    C->>S: render template and send
    C-->>MQ: on failure retry, then DLQ
```

**Microservice readiness.** The outbox stays with the producer. To extract notifications, move the consumer and `common/mail` to a notification service and disable the local consumer. The exchange and event contract do not change.

## 13. Implementation roadmap

| Phase | Scope                                                 | Priority |
| ----- | ----------------------------------------------------- | -------- |
| 1     | Registration, login, password hashing, validation     | P0       |
| 2     | JWT, refresh rotation, logout, session management     | P0       |
| 3     | RBAC, resource ownership, method security             | P0       |
| 4     | Email verification and password recovery              | P0       |
| 5     | Rate limiting, audit logs, secure error handling      | P0       |
| 6     | TOTP MFA, recovery codes, step-up authentication      | P1       |
| 7     | Android Keystore, biometric unlock, secure networking | P1       |
| 8     | Passkeys and advanced threat detection                | P2       |

P0 means required for the initial secure release. P1 and P2 are subsequent improvements, subject to the application's threat model.

## 14. Testing and references

### 14.1 Security testing

Use a combination of unit, integration, and security testing.

Recommended tools:

- JUnit 5 and Mockito for unit tests.
- Spring Security Test for authentication and authorization tests.
- Testcontainers for integration tests with the actual database and Redis.
- OWASP ZAP for API security testing.
- MobSF and OWASP MASTG-based testing for Android.

Minimum test coverage should verify:

- Passwords are never stored in plaintext.
- Login throttling and generic authentication errors work.
- Invalid, expired, and incorrectly signed JWTs are rejected.
- Issuer and audience validation work.
- Refresh-token rotation and reuse detection work.
- Logout and logout-all revoke sessions.
- Users cannot access other users' resources.
- Normal users cannot invoke administrator operations.
- DTOs prevent unauthorized property changes.
- MFA and recovery codes cannot be bypassed or reused.
- Password-reset tokens expire and cannot be reused.
- Android credentials are not stored or logged in plaintext.
- Invalid TLS certificates are rejected.
- Dependency failures do not grant access.
- Security events are logged without secrets.

### 14.2 Recommended technology choices

| Area                          | Recommendation                               |
| ----------------------------- | -------------------------------------------- |
| Authentication framework      | Spring Security                              |
| Password hashing              | Argon2id                                     |
| Access token                  | Short-lived JWT                              |
| Refresh token                 | Opaque, random, rotating token               |
| JWT signing                   | Asymmetric signing such as RS256 or ES256    |
| Authorization                 | RBAC plus resource ownership checks          |
| MFA                           | TOTP and recovery codes                      |
| Rate limiting                 | Redis-backed                                 |
| Session management            | Database-backed device sessions              |
| Email verification            | Single-use, expiring tokens                  |
| Android credential protection | Android Keystore-backed encryption           |
| Monitoring                    | Structured audit logs and Prometheus/Grafana |

If the application later needs multiple independent clients, third-party integrations, or multiple backend services, evaluate Spring Authorization Server instead of implementing a complete OAuth2 authorization server yourself. Spring Security Resource Server can protect the APIs.

### 14.3 Official references

- [OWASP Top 10:2025](https://owasp.org/Top10/2025/)
- [OWASP API Security Top 10:2023](https://owasp.org/API-Security/)
- [OWASP MASVS](https://mas.owasp.org/MASVS/)
- [OWASP Mobile Application Security Testing Guide](https://mas.owasp.org/MASTG/)
- [OWASP Cheat Sheet Series](https://owasp.org/www-project-cheat-sheets/)
- [Spring Security Reference](https://docs.spring.io/spring-security/reference/)
- [Spring Security Password Storage](https://docs.spring.io/spring-security/reference/features/authentication/password-storage.html)
- [Spring Security OAuth2 Resource Server JWT](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html)

## Core design principle

Spring Security should handle authentication infrastructure, while the application explicitly manages identity lifecycle, session lifecycle, account recovery, and business-level authorization. Security must be enforced by the backend, not merely by hiding functionality in the Android UI.
