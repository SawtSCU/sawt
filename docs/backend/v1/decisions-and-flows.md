# Backend V1: Architecture & Security Decisions and Flows

This document is the engineering rationale and Graduation Project (GP) defense reference for Sawt's Phase 1 (`V1`) backend. For each core mechanism, it explains **what the concept is**, **why Sawt needs it**, **how it is implemented and handled**, **why alternatives were rejected**, **trade-offs and failure modes**, and **step-by-step runtime flow diagrams**.

- **Structural blueprint, package tree & ERD:** [design.md](design.md)
- **HTTP API contract (source of truth):** [contracts/openapi.yml](../../../contracts/openapi.yml)
- **Implementation & verification tracker:** [checklist.md](checklist.md)

## Contents

- [1. Vertical Slice Architecture](#1-vertical-slice-architecture)
- [2. Password Hashing with Argon2id](#2-password-hashing-with-argon2id)
- [3. Brute-Force Protection, Rate Limiting, and Anti-Enumeration](#3-brute-force-protection-rate-limiting-and-anti-enumeration)
- [4. Single-Use Verification & Recovery Tokens (SHA-256 + Row Locking)](#4-single-use-verification--recovery-tokens-sha-256--row-locking)
- [5. Hybrid Token & Session Architecture (Stateless JWT + Rotating Refresh Token Families)](#5-hybrid-token--session-architecture-stateless-jwt--rotating-refresh-token-families)
- [6. JWT Signing: Symmetric (HS256) vs. Asymmetric (RS256 / ES256)](#6-jwt-signing-symmetric-hs256-vs-asymmetric-rs256--es256)
- [7. Multi-Level Authorization & Onboarding State Machine](#7-multi-level-authorization--onboarding-state-machine)
- [8. Mobile Credential Storage & Offline Session Handling](#8-mobile-credential-storage--offline-session-handling)
- [9. Dual-Transaction Security Auditing, PII Masking & Retention](#9-dual-transaction-security-auditing-pii-masking--retention)
- [10. Reliable Notification Delivery (Transactional Outbox + RabbitMQ)](#10-reliable-notification-delivery-transactional-outbox--rabbitmq)
- [11. Mobile Google OIDC Authentication & Account Linking](#11-mobile-google-oidc-authentication--account-linking)
- [12. References](#12-references)

---

## 1. Vertical Slice Architecture

### 1.1 What It Is

Traditional backend applications use **Horizontal Layered (N-Tier) Architecture**, grouping code by technical role (`controllers/`, `services/`, `repositories/`, `models/`). **Vertical Slice Architecture** instead organizes code around **business capabilities (features/domains)**—such as `auth`, `user`, `sync`, or `translation`. Each slice is a self-contained package (`com.sawt.<slice>`) that owns its HTTP and streaming endpoints, service logic, DTOs, validation rules, JPA entities, and package-private repositories from top to bottom.

### 1.2 Problem & Context in Sawt

Sawt's backend evolves across four distinct phases (Auth/Onboarding, Offline Sync & Account Erasure, Real-Time Streaming Sign Translation, and Speech/Model Delivery). In a horizontal layered structure, adding a new phase touches every global folder and encourages services to reach directly into unrelated database tables, creating a tightly coupled monolith.

### 1.3 Our Decision & Handling Techniques

- **Feature Slices (`com.sawt.<slice>`):** Every domain lives in its own top-level package (`com.sawt.auth`, `com.sawt.user` in V1).
- **Package-Private Persistence:** Spring Data JPA repositories (`RefreshTokenRepository`, `UserRepository`, etc.) are declared package-private (no `public` modifier) so the Java compiler prevents other slices from querying or mutating another slice's tables directly.
- **Explicit Inter-Slice Contracts:** When `com.sawt.auth` needs to look up a user, verify an email, or register a device, it calls explicit public methods on `UserService` or publishes an internal Spring application event (`NotificationRequested`).
- **Shared Kernel (`com.sawt.common`):** Reserved strictly for cross-cutting technical infrastructure (`security`, `exception`, `audit`, `notification`, `mail`, `config`). Dependency direction is strictly one-way: feature slices may depend on `common`, but `common` never depends on feature slices.

```mermaid
flowchart TB
    subgraph Slices["Feature Slices (Domain Capabilities)"]
        Auth["com.sawt.auth<br/>Controllers, Services, DTOs,<br/>RefreshToken & OneTimeToken Entities/Repos"]
        User["com.sawt.user<br/>Controllers, UserService, OnboardingService,<br/>User, Profile, Device, SetupProgress Entities/Repos"]
    end

    subgraph Common["Shared Kernel (com.sawt.common)"]
        Sec["common.security<br/>JwtService, RateLimitFilter, SecurityConfig"]
        Aud["common.audit<br/>AuditService, AuditRetentionJob"]
        Notif["common.notification & mail<br/>Transactional Outbox, RabbitMQ, SMTP"]
        Exc["common.exception<br/>GlobalExceptionHandler, ErrorResponse"]
    end

    Auth -->|"Public API calls<br/>(UserService)"| User
    Auth -->|"Publishes Spring Events<br/>(NotificationRequested)"| Notif
    Auth --> Sec & Aud & Exc
    User --> Sec & Aud & Exc
```

### 1.4 Alternatives Considered & Why Rejected

- **Horizontal Layered Architecture (`controllers/`, `services/`, `repositories/`):** Rejected because all repositories must be `public` to be called from `services/`, making it trivial for developers to bypass domain rules by injecting any repository anywhere.
- **Microservices from Day 1:** Rejected because running separate deployables for `auth`, `user`, and `sync` introduces distributed transactions, network serialization overhead, and operational complexity before the workload requires independent scaling. Vertical slices inside a modular monolith give clean boundaries now and make extracting a slice (like the Phase 3 Python AI worker) straightforward later.

### 1.5 Trade-offs & Defense Q&A

- **Trade-off:** Cross-slice joins are intentionally avoided; slices coordinate in application code or via explicit SPI interfaces (such as Phase 2's `ErasureStep`).
- **Defense Q&A — _"How do you prevent a developer from turning Vertical Slices into a distributed-monolith mess inside one JVM?"_** By keeping repositories package-private, forbidding circular slice dependencies, and using Spring's in-process `@TransactionalEventListener` for decoupled side effects (like queuing emails) within the same database transaction.

---

## 2. Password Hashing with Argon2id

### 2.1 What It Is

**Password hashing** transforms a secret password into a fixed-length, irreversible digest using a one-way cryptographic function and a unique random **salt** (random bytes added before hashing so two users with the same password never share the same hash).

**Argon2** (winner of the 2015 Password Hashing Competition, standardized in [RFC 9106](https://www.rfc-editor.org/rfc/rfc9106.html)) is a **memory-hard** key derivation function. Unlike CPU-only hashes, Argon2 forces the verifier to allocate and repeatedly read/write a large block of RAM (`m`) over multiple passes (`t`) across parallel lanes (`p`). It has three variants:

- **Argon2d:** Data-dependent memory access (fastest defense against GPU cracking, but vulnerable to side-channel timing attacks).
- **Argon2i:** Data-independent memory access (resists side-channel attacks, but weaker against time-memory trade-off attacks).
- **Argon2id:** A hybrid that runs Argon2i on the first pass and Argon2d on subsequent passes, combining side-channel resistance with strong GPU/ASIC resistance.

### 2.2 Problem & Context in Sawt

Human passwords have low, predictable entropy. If an attacker obtains a database dump (`users.password_hash`), they can run offline dictionary and brute-force attacks at billions of guesses per second on GPUs or custom ASICs unless each guess is computationally and memory-wise expensive.

### 2.3 Our Decision & Handling Techniques

- **Algorithm:** **Argon2id only** (via Spring Security's `Argon2PasswordEncoder` / BouncyCastle), with no legacy fallback.
- **Configured Parameters in Sawt:**
  - **Salt length:** 16 bytes (128 bits, cryptographically random per password)
  - **Hash output length:** 32 bytes (256 bits)
  - **Parallelism (`p`):** 1 lane
  - **Memory cost (`m`):** 65,536 KiB (**64 MiB** RAM per hash calculation)
  - **Iterations (`t`):** 3 passes
- **Self-Describing PHC String Format:** The stored column `users.password_hash` contains the algorithm, version, parameters, Base64 salt, and Base64 hash (e.g., `$argon2id$v=19$m=65536,t=3,p=1$<salt>$<hash>`). If parameters are increased in the future, existing hashes still verify cleanly and can be transparently re-hashed on next login.
- **Nullable for Federated Auth:** `password_hash` is nullable to support future Google OAuth-only accounts (`users.google_sub`) without dummy passwords.

### 2.4 Alternatives Considered & Why Rejected

| Algorithm                                     | Why Rejected                                                                                                                                                                                                                                  |
| :-------------------------------------------- | :-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Fast Hashes (`SHA-256`, `SHA-512`, `MD5`)** | Designed for speed, not password storage. Modern GPUs compute tens of billions of SHA-256 hashes per second, making offline cracking trivial even with salts.                                                                                 |
| **PBKDF2**                                    | CPU-hard only (uses minimal RAM). Attackers can parallelize thousands of PBKDF2 cores on cheap GPUs/ASICs. Useful only when strict FIPS-140 compliance forbids newer algorithms.                                                              |
| **bcrypt**                                    | Silently truncates passwords longer than **72 bytes** (which breaks long passphrases or multi-byte Arabic UTF-8 strings where each character takes 2 bytes) and uses only 4 KiB of state, offering much weaker memory hardness than Argon2id. |
| **scrypt**                                    | Memory-hard, but lacks Argon2id's hybrid protection against cache-timing side-channel attacks and flexible independent tuning of memory vs. time.                                                                                             |

### 2.5 Trade-offs & Defense Q&A

- **Trade-off (Security vs. Denial-of-Service):** Every login or signup allocates **64 MiB** of server RAM for the duration of the hash (~100–250 ms). If 50 concurrent login requests hit the API simultaneously, hashing alone consumes ~3.2 GiB of RAM.
- **Handling Technique:** Rate limiting (`RateLimitFilter`, Section 3) sits _in front_ of the controller so flood requests are rejected with `429 Too Many Requests` before Argon2id is ever invoked.

---

## 3. Brute-Force Protection, Rate Limiting, and Anti-Enumeration

### 3.1 What It Is

- **Rate Limiting (Token Bucket):** Controls how frequently a client can call an endpoint. Each client key gets a bucket holding $N$ tokens that refills at a fixed rate; when the bucket is empty, requests are rejected with `HTTP 429 Too Many Requests` and a `Retry-After` header.
- **Account Enumeration:** A vulnerability where an attacker can tell whether an email address is registered by observing differences in HTTP status codes, response messages (e.g., _"Email not found"_ vs. _"Wrong password"_), or response timing.

### 3.2 Problem & Context in Sawt

Because Sawt serves Deaf and speech-impaired users, revealing whether a specific person has an account in an assistive health/disability app is a direct privacy leak. In addition, unthrottled auth endpoints allow credential stuffing (testing leaked email/password pairs) and Argon2id CPU/RAM exhaustion.

### 3.3 Our Decision & Handling Techniques

- **Token-Bucket Throttling (`Bucket4j`):** `RateLimitFilter` enforces per-endpoint token buckets before request processing:
  - Protected routes in V1: `signup`, `login`, `refresh`, `forgot-password`, and `resend-verification`.
  - When exceeded, the filter writes a `RATE_LIMIT_EXCEEDED` audit event in an independent transaction and returns `429 RATE_LIMITED` with `Retry-After`.
- **No Permanent Account Lockout:** Temporary throttling is used instead of permanent lockouts. If 5 failed logins permanently locked an account, an attacker could lock out legitimate Sawt users on purpose (Denial of Service) just by typing their email and guessing wrong 5 times.
- **Anti-Enumeration Responses:**
  - `POST /api/v1/auth/login`: Returns the exact same `401 INVALID_CREDENTIALS` error whether the email does not exist or the password is wrong.
  - `POST /api/v1/auth/forgot-password` & `POST /api/v1/auth/resend-verification`: Always return `200 OK` with a generic confirmation message regardless of whether the email exists or is already verified.
  - `POST /api/v1/auth/signup`: If an email is already registered, the API avoids leaking account details in public error messages.

### 3.4 Alternatives Considered & Why Rejected

- **Fixed-Window Counter vs. Token Bucket (Bucket4j):** Fixed-window counters allow a 2x burst at the boundary between two windows (e.g., 10 requests at `12:00:59` and 10 at `12:01:00`). Token bucket smoothly enforces both burst capacity and sustained refill rate.
- **Permanent Account Lockout after $N$ Failures:** Rejected because it enables trivial targeted Denial-of-Service against known user emails.

### 3.5 Trade-offs & Current V1 Gaps

- **V1 Implementation vs. Multi-Instance Production:** V1 stores Bucket4j state in an in-memory `ConcurrentHashMap` keyed by client IP (`X-Forwarded-For` when behind a trusted proxy).
- **Production Upgrade Path (Tracked in [checklist.md](checklist.md)):**
  1. Back Bucket4j with **Redis** (`infra/docker-compose.yaml`) so rate limits are shared across multiple API replicas.
  2. Rate-limit by **both IP and normalized email identifier** (so a botnet rotating IPs still hits the per-account bucket, while a shared university/hospital NAT IP isn't unfairly blocked by one noisy client).
  3. Extend `RateLimitFilter` to cover `reset-password` and `verify-email`.

---

## 4. Single-Use Verification & Recovery Tokens (SHA-256 + Row Locking)

### 4.1 What It Is

When a user signs up or requests a password reset, the server sends an email containing a **one-time bearer token** (`one_time_tokens` table). Anyone who possesses that token string within its validity window can complete the action.

### 4.2 Problem & Context in Sawt

If the server stored raw verification or password-reset tokens in PostgreSQL, a read-only SQL injection or database backup leak would let an attacker immediately hijack accounts by reading unconsumed reset tokens. Furthermore, if two concurrent HTTP requests submit the same reset token at the exact same millisecond, a race condition (TOCTOU — Time-of-Check to Time-of-Use) could consume the token twice.

### 4.3 Our Decision & Handling Techniques

1. **High-Entropy Generation:** `OneTimeTokenService` generates **32 cryptographically random bytes (256 bits)** using `SecureRandom` and encodes them as a 43-character URL-safe Base64 string.
2. **SHA-256 Digest Storage (`token_hash`):** Only the hex-encoded **SHA-256 hash** of the raw token is stored in `one_time_tokens.token_hash` (with a unique B-tree index `uq_one_time_tokens_hash`). The raw token exists only in memory and in the transactional outbox payload until the email is dispatched.
3. **Purpose Binding (`type`):** Each token is bound to its `OneTimeTokenType` (`EMAIL_VERIFICATION` or `PASSWORD_RESET`). A verification token hash is rejected if submitted to `/reset-password`.
4. **Prior Token Invalidation:** Requesting a new verification or reset link invalidates all prior unused tokens of the same `(user_id, type)` (indexed by `idx_one_time_tokens_user_type`).
5. **Short TTL (10 Minutes):** Tokens expire 10 minutes after creation (`sawt.auth.one-time-token.expiration-seconds=600`).
6. **Pessimistic Row Locking (`SELECT ... FOR UPDATE`) & Atomic Side Effects:**
   - When a token is submitted, the repository acquires a **pessimistic write lock** on the token row (`@Lock(LockModeType.PESSIMISTIC_WRITE)`).
   - Within a single database transaction, the service verifies `used_at IS NULL` and `expires_at > now()`, sets `used_at = now()`, updates `users.password_hash` (or `email_verified = true`), and—on password reset—revokes all active refresh tokens for that user before issuing a fresh session.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant A as AuthService / OneTimeTokenService
    participant DB as PostgreSQL
    participant O as EventOutbox (RabbitMQ Relay)

    rect rgb(240, 248, 255)
    Note over C,O: Phase A: Requesting a Password Reset
    C->>A: POST /api/v1/auth/forgot-password { email }
    A->>DB: Find user by email
    alt User exists
        A->>A: Generate 32-byte SecureRandom token
        A->>A: Compute SHA-256(rawToken)
        A->>DB: Invalidate old PASSWORD_RESET tokens for user
        A->>DB: INSERT one_time_tokens (token_hash, expires_at = +10m)
        A->>O: INSERT event_outbox (PENDING, rawToken in reset link)
        Note right of DB: Single atomic DB commit
    end
    A-->>C: 200 OK (Generic anti-enumeration response)
    end

    rect rgb(245, 255, 245)
    Note over C,O: Phase B: Consuming the Reset Token
    C->>A: POST /api/v1/auth/reset-password { token, newPassword }
    A->>A: Compute SHA-256(token)
    A->>DB: SELECT ... FROM one_time_tokens WHERE token_hash = ? FOR UPDATE
    alt Token missing, wrong type, expired, or used_at != NULL
        A-->>C: 400 / 401 Invalid or expired token
    else Valid and unused
        A->>DB: UPDATE one_time_tokens SET used_at = now()
        A->>DB: UPDATE users SET password_hash = Argon2id(newPassword)
        A->>DB: UPDATE refresh_tokens SET revoked_at = now() WHERE user_id = ?
        A->>DB: INSERT new refresh_token + audit_log (PASSWORD_RESET_COMPLETED)
        A-->>C: 200 OK (Returns new Access JWT + Refresh Token)
    end
    end
```

### 4.4 Alternatives Considered & Why Rejected

- **Why SHA-256 here when we rejected SHA-256 for passwords in Section 2?**
  - _Defense Answer:_ Human passwords have low entropy (~30–50 bits), so an attacker can enumerate candidates offline unless the hash is slow (Argon2id). A generated token has **256 bits of uniform cryptographic entropy** ($2^{256} \approx 1.15 \times 10^{77}$ possibilities). Brute-forcing a 256-bit value is physically impossible even with SHA-256, and SHA-256 takes microseconds and zero extra RAM—allowing O(1) indexed database lookup (`WHERE token_hash = ?`) which salted Argon2id cannot do!
- **6-Digit Numeric OTP vs. 256-Bit URL Token:** A 6-digit code has only $10^6$ (1 million) combinations (~20 bits of entropy) and requires strict per-token attempt counters to prevent brute-forcing within 10 minutes. A 256-bit URL-safe token is unguessable and activates in one tap from the user's email client.

### 4.5 Trade-offs & Failure Modes

- **Database Table Growth:** Consumed and expired rows remain in `one_time_tokens` with `used_at` or past `expires_at`. Security correctness never depends on deleting expired rows because `expires_at > now()` and `used_at IS NULL` are checked on every read.

---

## 5. Hybrid Token & Session Architecture (Stateless JWT + Rotating Refresh Token Families)

### 5.1 What It Is

Modern mobile APIs separate authentication credentials into two tiers:

1. **Access Token (Short-lived Stateless JWT):** A compact, digitally signed JSON payload (`sub`, `email`, `iat`, `exp`, `iss`) sent in `Authorization: Bearer <jwt>` on every API request. The server verifies its cryptographic signature in memory without querying the database on every call.
2. **Refresh Token (Long-lived Stateful Opaque Token):** A random secret stored in the database (`refresh_tokens` table) used exclusively at `POST /api/v1/auth/refresh` to obtain a new token pair when the access token expires.
3. **Refresh Token Rotation & Family Tracking:** Every time a refresh token is used, it is marked consumed/revoked (`replaced_by_id`) and a brand-new refresh token is issued sharing the same `family_id`. If an already-rotated token is ever presented again, the server knows the token was stolen and replayed, and immediately revokes the **entire `family_id`**.

### 5.2 Problem & Context in Sawt

A mobile assistive app cannot ask a Deaf user to type their password every 15 minutes—sessions must last for weeks (30 days). However:

- If we used a **30-day stateless JWT** alone, it could never be revoked on logout, password reset, or device theft without a database lookup on every request.
- If we used a **static 30-day refresh token** without rotation, a stolen refresh token could be silently used by an attacker alongside the legitimate user for a month without detection.

### 5.3 Our Decision & Handling Techniques

- **Access Token TTL:** **15 minutes (`900s`)**. Keeps the stateless revocation blind spot small while avoiding frequent database hits during active translation/sync sessions.
- **Refresh Token TTL:** **30 days (`2,592,000s`)**, generated as 32 random bytes (256 bits) and stored as a **SHA-256 `token_hash`** in `refresh_tokens`.
- **Session & Device Binding:** Each refresh token row links to `user_id` and `device_id` (`devices` table), enabling both single-session logout and _"logout from all devices"_ (`logoutAllDevices = true`).
- **Atomic Rotation with Zero Grace Window (`family_id` + `replaced_by_id`):**
  - On `POST /api/v1/auth/refresh`, `TokenService` locks the refresh token row (`SELECT ... FOR UPDATE`).
  - **Case 1 — Valid & Unused (`revoked_at IS NULL`, `replaced_by_id IS NULL`, `expires_at > now()`):** Creates a successor token in the same `family_id`, sets `revoked_at = now()` and `replaced_by_id = newToken.id` on the old row, and returns the new pair.
  - **Case 2 — Reuse Detected (`replaced_by_id IS NOT NULL` or already revoked):** Assumes token compromise/theft. The server immediately revokes **every token sharing that `family_id`** (`UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = ?`), logs a `REFRESH_TOKEN_REUSE_DETECTED` audit event, and forces full re-authentication.

```mermaid
sequenceDiagram
    autonumber
    participant Legit as Legitimate Phone
    participant Attacker as Attacker (Stolen RT_1)
    participant API as AuthService / TokenService
    participant DB as PostgreSQL (refresh_tokens)

    Note over Legit,DB: Initial Login creates Family F1 with Refresh Token RT_1
    Legit->>API: POST /api/v1/auth/refresh (presents RT_1)
    API->>DB: SELECT RT_1 FOR UPDATE (revoked_at IS NULL)
    API->>DB: INSERT RT_2 (family_id = F1)
    API->>DB: UPDATE RT_1 SET revoked_at = now(), replaced_by_id = RT_2
    API-->>Legit: 200 OK (New Access JWT + RT_2)

    rect rgb(255, 235, 235)
    Note over Attacker,DB: Later: Attacker replays stolen RT_1 (or Legit Phone replays after Attacker rotated)
    Attacker->>API: POST /api/v1/auth/refresh (presents already-used RT_1)
    API->>DB: SELECT RT_1 FOR UPDATE (sees replaced_by_id = RT_2!)
    API->>DB: UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = F1
    Note right of DB: Both RT_1 and RT_2 are now revoked!
    API->>DB: INSERT audit_log (REFRESH_TOKEN_REUSE_DETECTED, REQUIRES_NEW)
    API-->>Attacker: 401 Unauthorized (Session compromised)
    end

    Legit->>API: Next refresh with RT_2
    API->>DB: Sees RT_2 is revoked
    API-->>Legit: 401 Unauthorized -> App prompts user to sign in again
```

### 5.4 Alternatives Considered & Why Rejected

- **Server-Side Opaque Session ID on Every Request:** Requires a PostgreSQL or Redis lookup on every single HTTP request, including every translation request. Rejected to keep hot-path API & streaming authentication stateless.
- **Refresh Grace Window (e.g., allowing a rotated token to work for 10 seconds):** Often used for flaky web clients, but creates a 10-second window where an attacker and victim can both use a stolen token without triggering theft detection. Rejected in V1; instead, the Android OkHttp authenticator serializes refresh calls with a mutex so concurrent mobile requests never send duplicate refresh calls.

### 5.5 Trade-offs & Defense Q&A

- **Residual Access-Token Exposure Window:** When a session family is revoked (logout, password reset, or theft detection), an already-issued Access JWT remains cryptographically valid for up to **15 minutes** on endpoints that only check the JWT signature.
- **Mitigation:** Sensitive state-changing operations (such as Phase 2 account sync, export, and deletion) verify user existence/password in PostgreSQL rather than trusting the JWT claim alone.

---

## 6. JWT Signing: Symmetric (HS256) vs. Asymmetric (RS256 / ES256)

### 6.1 What It Is

A JSON Web Token (JWT) consists of `Header.Payload.Signature`. The signature proves the token was not modified:

- **Symmetric Signing (`HS256` — HMAC with SHA-256):** Uses a **single shared secret key** both to sign new tokens and to verify incoming tokens.
- **Asymmetric Signing (`RS256` — RSA 2048+ or `ES256` — ECDSA P-256 with SHA-256):** Uses a **private key** (kept exclusively by the authentication issuer) to sign tokens, and a mathematical **public key** (shared freely via a JWKS endpoint) for other services to verify tokens.

### 6.2 Problem & Context in Sawt

In Phase 1, `apps/api` is a single Spring Boot service that both issues and verifies JWTs. However, in Phase 3+, Sawt introduces a separate **Python Model Worker** (`apps/model-worker`) and potential downstream services that need to verify JWTs without being able to mint fake tokens.

### 6.3 Our Decision & Implementation

- **Implemented Asymmetric Signing (`RS256` with `kid` Rotation & JWKS):** `JwtService` signs and verifies access JWTs using **RSA-2048 (`RS256`)** backed by `JwtProperties` (`sawt.jwt.private-key`, `sawt.jwt.key-id`, `sawt.jwt.allow-ephemeral-key`, `sawt.jwt.previous-public-keys`) and `JwtKeyMaterial`:
  1. **Private Key Isolation:** Only `apps/api` holds the PKCS#8 private key (`JWT_PRIVATE_KEY`) to mint JWTs; the matching `RSAPublicKey` is derived mathematically from the `RSAPrivateCrtKey` so keypairs can never drift out of sync. (Local dev/tests can opt into `allow-ephemeral-key: true`; production fails fast if no private key is supplied.)
  2. **Public Key Verification (JWKS):** `JwksController` (`GET /.well-known/jwks.json`) publishes the active and any retired public keys as an RFC 7517 JWK Set (`Cache-Control: max-age=300, public`). PowerSync and downstream services (such as `apps/model-worker`) verify tokens using only public keys and cannot forge tokens.
  3. **Zero-Downtime Key Rotation (`kid`):** Each JWT header includes a Key ID (`kid`), defaulting to the RFC 7638 SHA-256 thumbprint of the public key. During rotation, `sawt.jwt.previous-public-keys` keeps the retired public key in both `/.well-known/jwks.json` and `JwtDecoder` until all prior 15-minute access tokens expire.
  4. **Algorithm Pinning:** `JwtService.jwtDecoder()` uses Nimbus `JWSVerificationKeySelector` pinned strictly to `RS256` (rejecting `"alg": "none"` and blocking RSA-public-key-as-HMAC-secret algorithm confusion attacks per [RFC 8725](https://www.rfc-editor.org/rfc/rfc8725.html)).

```mermaid
flowchart LR
    subgraph Symmetric["Superseded: Symmetric (HS256)"]
        direction LR
        S1["Auth Slice"] -- "Signs with<br/>Shared Secret" --> JWT1["JWT"]
        JWT1 -- "Verifies with<br/>SAME Shared Secret" --> S2["API / Worker<br/>(Can also forge JWTs if compromised!)"]
    end

    subgraph Asymmetric["Implemented: Asymmetric (RS256 + JWKS)"]
        direction LR
        A1["apps/api JwtService<br/>(Holds PKCS#8 Private Key)"] -- "Signs with<br/>Private Key (RS256 + kid)" --> JWT2["JWT"]
        JWT2 -- "Verifies with<br/>Public Key (/.well-known/jwks.json)" --> A2["Spring Security, PowerSync & Worker<br/>(Cannot forge tokens)"]
    end
```

### 6.4 Trade-offs & Defense Q&A

- **Defense Q&A — _"Does signing a JWT with RS256 hide its payload?"_** No! A signed JWT (JWS) is **integrity-protected, not encrypted**—anyone can Base64-decode the payload and read the claims. That is why Sawt puts only `sub` (user UUID), `email`, and timestamps in JWT claims, and never stores secrets, health records, or passwords inside a JWT.

---

## 7. Multi-Level Authorization & Onboarding State Machine

### 7.1 What It Is

**Authentication (`AuthN`)** answers _"Who are you?"_ (verified by JWT). **Authorization (`AuthZ`)** answers _"What are you allowed to read or mutate, and in what order?"_ According to OWASP API Security Top 10, authorization must be enforced at three levels:

1. **Object-Level Authorization (BOLA / IDOR protection):** Preventing User A from accessing User B's rows by changing an ID in the URL or JSON body.
2. **Property-Level Authorization (Mass Assignment protection):** Preventing a client from injecting internal fields like `emailVerified: true`, `role: "ADMIN"`, or `createdAt` in a JSON payload.
3. **Function- & State-Level Authorization:** Enforcing business state machines and role checks on the server regardless of what screens the mobile UI hides.

### 7.2 Problem & Context in Sawt

Sawt's wearable sEMG+IMU armband requires a strict 4-step hardware & safety setup before sign translation is reliable and safe:

1. `CONNECTION` (Pair Bluetooth armband)
2. `CALIBRATION` (Calibrate 8-channel sEMG baseline)
3. `EMERGENCY_SETUP` (Configure distress SOS behavior)
4. `PHONE_COMPATIBILITY` (Verify TTS/audio permissions)

If the client could skip `CALIBRATION` or submit steps out of order, the translation model would receive uncalibrated sEMG noise.

### 7.3 Our Decision & Handling Techniques

- **JWT-Derived Identity Scoping (Object-Level):** Endpoints under `/api/v1/me` and `/api/v1/users/me/*` never accept a `userId` in the path or request body; the controller extracts the authenticated `UUID userId` directly from `Jwt.getSubject()`.
- **Dedicated Java `record` DTOs (Property-Level):** Controllers never bind request JSON to `@Entity` classes (`User`, `UserProfile`, `SetupProgress`). Narrow request records (`UpdateProfileRequest`, `OnboardingProfileRequest`, `UpdateSetupStatusRequest`) expose only user-editable fields with Jakarta Bean Validation (`@NotBlank`, `@Size`, `@Pattern`).
- **Separate Language Triplet Storage:** Because Sawt bridges Deaf signers and hearing Arabic speakers, `user_profiles` stores three independent language settings rather than a single locale:
  1. `arabic_audio_language` (e.g., `ar-EG` for spoken output)
  2. `sign_language_dialect` (e.g., `egyptian` for ESL recognition)
  3. `interface_language` (`ar` or `en` for app UI and localized emails)
- **Server-Enforced Onboarding State Machine (`SetupStep` + `OnboardingService`):**
  - `setup_progress` is initialized at signup with `current_step = CONNECTION`.
  - `SetupStep.canComplete(currentStep, completedStep)` verifies that the submitted step matches the exact expected step (`CONNECTION` → `CALIBRATION` → `EMERGENCY_SETUP` → `PHONE_COMPATIBILITY`). Skipping ahead returns `400 Bad Request` (`INVALID_SETUP_STEP_ORDER`); re-submitting an already completed step is handled idempotently.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> CONNECTION : User Signup
    CONNECTION --> CALIBRATION : PATCH /setup-status<br/>(step = CONNECTION)
    CALIBRATION --> EMERGENCY_SETUP : PATCH /setup-status<br/>(step = CALIBRATION)
    EMERGENCY_SETUP --> PHONE_COMPATIBILITY : PATCH /setup-status<br/>(step = EMERGENCY_SETUP)
    PHONE_COMPATIBILITY --> COMPLETED : PATCH /setup-status<br/>(step = PHONE_COMPATIBILITY)
    COMPLETED --> [*]

    note right of CALIBRATION
        Out-of-order jumps (e.g. CONNECTION -> EMERGENCY_SETUP)
        are rejected by OnboardingService with 400 Bad Request.
    end note
```

---

## 8. Mobile Credential Storage & Offline Session Handling

### 8.1 What It Is

On Android, storing raw tokens in `SharedPreferences` or SQLite leaves them exposed if a device backup is extracted or root access is gained. **Android Keystore** provides hardware-backed (TEE / StrongBox) cryptographic keys that never leave the secure hardware module.

### 8.2 Our Decision & Handling Techniques

- **Access Token in Volatile RAM:** Held only in process memory (`AuthState`). If the app is killed, a fresh access token is obtained on launch using the refresh token.
- **Refresh Token Encrypted via Android Keystore:** Encrypted with an AES-256-GCM key held inside the Android Keystore before persisting to disk.
- **Distinguishing Network Drop from Session Revocation:**
  - When a user in a low-connectivity area triggers a token refresh and receives a **network timeout or `5xx` error**, the client **retains** its refresh token and falls back to offline mode (Phase 2 local Room data + Phase 3 on-device translation model).
  - The client wipes local credentials **only** when the server explicitly returns `401 Unauthorized` on refresh (confirming expiry or revocation) or when the user taps Logout.

---

## 9. Dual-Transaction Security Auditing, PII Masking & Retention

### 9.1 What It Is

A **Security Audit Log** (`audit_log` table) is an immutable chronological trail of security-relevant events (signups, logins, failed logins, token rotations, reuse alerts, password resets, rate-limit hits).

- **PII Masking:** Obscuring part of an identifier in diagnostic logs (`omar@example.com` → `o***@example.com`) so operators can debug delivery without exposing full personal data.
- **Secret Redaction:** Replacing sensitive values (`password`, `token`, `secret`) with `[REDACTED]` before persisting metadata.

### 9.2 Problem & Context in Sawt

Auditing faces a classic database transaction paradox:

1. If a user **succeeds** in resetting their password, we want the `PASSWORD_RESET_COMPLETED` audit row to commit **if and only if** the password change commits (if the audit write fails, the password change must roll back — **fail-closed**).
2. Conversely, if an attacker **fails** to log in or triggers a **rate-limit or token-reuse error**, the controller throws an exception that **rolls back** the request's transaction. If the audit insert used the same transaction, the rollback would erase the `LOGIN_FAILED` or `REFRESH_TOKEN_REUSE_DETECTED` audit record!

### 9.3 Our Decision & Handling Techniques

1. **Dual-Transaction Strategy (`Propagation.REQUIRED` vs. `Propagation.REQUIRES_NEW`):**
   - **Success Events (`USER_REGISTERED`, `LOGIN_SUCCESS`, `PASSWORD_RESET_COMPLETED`, etc.):** Join the caller's transaction (`REQUIRED`). If `audit_log` persistence fails, the entire business operation rolls back (fail-closed).
   - **Failure / Attack Events (`LOGIN_FAILED`, `RATE_LIMIT_EXCEEDED`, `REFRESH_TOKEN_REUSE_DETECTED`):** Execute in a dedicated independent transaction (`@Transactional(propagation = Propagation.REQUIRES_NEW)`). Even when the outer request throws `401` or `429` and rolls back, the independent audit transaction commits durably.
2. **Automated Secret Redaction & Header Hygiene:**
   - `AuditService` recursively scans `metadata` map keys case-insensitively: any key containing `password`, `token`, or `secret` has its value replaced with `"[REDACTED]"`.
   - `User-Agent` is truncated to 512 characters to prevent log-bloat attacks, and `X-Forwarded-For` is trusted only when `sawt.security.trust-forwarded-headers=true`.
   - Email addresses in application logs are masked (`o***@example.com`).
3. **Batched 90-Day Retention Cleanup (`AuditRetentionJob`):**
   - Runs daily at `03:30` server time.
   - Deletes audit records older than 90 days (`sawt.audit.retention-days=90`) in **batches of 500 rows per transaction** until fewer than 500 remain.
4. **Decoupled Lifecycle on User Deletion (`ON DELETE SET NULL`):**
   - `audit_log.user_id` uses `ON DELETE SET NULL`. When a user deletes their account in Phase 2, the foreign key becomes `NULL` while preserving the anonymized security timeline until the 90-day cutoff.

```mermaid
flowchart TD
    Req["Incoming Auth Request"] --> Check{"Outcome?"}

    Check -->|"Business Success<br/>(e.g. Password Reset)"| Tx1["Join Caller Transaction<br/>(Propagation.REQUIRED)"]
    Tx1 --> Write1["Write Business State + Audit Row"]
    Write1 --> Commit1{"Audit Write OK?"}
    Commit1 -->|"Yes"| Done1["Commit Both Atomically"]
    Commit1 -->|"No (DB Error)"| Rollback1["Rollback Business Change<br/>(Fail-Closed Guarantee)"]

    Check -->|"Security Rejection<br/>(e.g. LOGIN_FAILED / 429 / Reuse)"| Tx2["Suspend Caller Tx & Open New Tx<br/>(Propagation.REQUIRES_NEW)"]
    Tx2 --> Write2["Commit Audit Row Independently"]
    Write2 --> Throw["Outer Tx Rolls Back & Returns 401 / 429<br/>(Audit Evidence Survives!)"]
```

### 9.4 Alternatives Considered & Why Rejected

- **Logging Only to stdout / Text Files instead of PostgreSQL:** Text logs are harder to query per user (`idx_audit_log_user_created`), cannot participate in ACID fail-closed transactions with business state, and cannot be included in Phase 2's per-user GDPR data export.
- **Single Unbatched `DELETE FROM audit_log WHERE created_at < cutoff`:** On a table with millions of rows, a single massive `DELETE` holds long table/index locks and bloats PostgreSQL's Write-Ahead Log (WAL). Deleting in loops of 500 rows bounds lock duration to a few milliseconds per batch.

---

## 10. Reliable Notification Delivery (Transactional Outbox + RabbitMQ)

### 10.1 What It Is

When a business operation must both **update a database** (e.g., create user + verification token) and **send a message to an external system** (e.g., RabbitMQ or an SMTP email server), doing both directly in one request creates the **Dual-Write Problem**:

- If you send the email _before_ the DB commit and the DB commit fails, the user receives a broken verification link for an account that doesn't exist.
- If you send the email _after_ the DB commit and the SMTP/RabbitMQ broker is down (or the server crashes at that line), the user is registered in the DB but never receives their verification email.

The **Transactional Outbox Pattern** solves this by writing the outbound message as a row in an `event_outbox` table **inside the exact same PostgreSQL transaction** as the business change. A background **Relay** then polls `event_outbox`, publishes due events to the message broker, and marks them `SENT`.

### 10.2 Problem & Context in Sawt

Email verification is mandatory before a password-registered Sawt user can log in. If signup succeeds in PostgreSQL but the verification email is lost due to a transient SMTP or broker glitch, the user is locked out of their new account. At the same time, slow SMTP handshakes (often 1–3 seconds) must never block the HTTP response thread of `/api/v1/auth/signup`.

### 10.3 Our Decision & Handling Techniques

1. **In-Transaction Outbox Write (`BEFORE_COMMIT`):**
   - `AuthService` publishes a `NotificationRequested` Spring event.
   - `OutboxEventListener` (`@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)`) serializes the event into `event_outbox` (`status = PENDING`, `attempts = 0`, `next_attempt_at = now()`) within the caller's PostgreSQL transaction.
2. **Concurrent-Safe Polling Relay (`FOR UPDATE SKIP LOCKED`):**
   - `OutboxRelay` runs on a short schedule, querying due `PENDING` rows via composite index `idx_event_outbox_status_next` using `SELECT ... FOR UPDATE SKIP LOCKED`.
   - `SKIP LOCKED` allows multiple Spring Boot API instances to poll `event_outbox` in parallel without ever picking up the same row or blocking each other!
3. **Broker Durability & Synchronous Publisher Confirms:**
   - The relay publishes persistent messages (`deliveryMode = PERSISTENT`) to RabbitMQ exchange `sawt.notifications` and waits up to 5 seconds for a **RabbitMQ Publisher Confirm (ACK)** before marking the row `SENT`.
4. **Immediate Payload Scrubbing & Retention (`OutboxCleanupJob`):**
   - Because the `event_outbox.payload` JSON contains the raw verification/reset link, **as soon as RabbitMQ confirms receipt, the relay sets `payload = NULL`**, keeping only the row metadata (`status = SENT`, `sent_at`) for 7 days of operational diagnostics.
   - If publishing fails, `attempts` is incremented and `next_attempt_at` is scheduled with **exponential backoff**: $\min(30\text{s} \times 2^{\text{attempts}-1}, 1800\text{s})$. After 10 failed attempts, the row transitions to `DEAD` (retained for 24 hours for operator inspection, then purged by `OutboxCleanupJob`).
5. **Consumer Idempotency & Dead-Letter Queue (DLQ):**
   - `EmailNotificationConsumer` renders localized (`ar` / `en`) Thymeleaf HTML templates and sends via SMTP (`Mailpit` in dev, pluggable SMTP in prod).
   - Because the Outbox-to-RabbitMQ handoff is **at-least-once** (if the relay crashes after RabbitMQ ACK but before committing `status = SENT`, it will republish on restart), each message carries the outbox UUID `id` as its `messageId`. The consumer maintains a bounded in-memory deduplication cache (`ConcurrentHashMap` with 1-hour TTL, max 10,000 entries) to suppress duplicate sends, and routes unrecoverable failures to a RabbitMQ Dead-Letter Queue (`sawt.notifications.email.dlq`).

```mermaid
sequenceDiagram
    autonumber
    participant Client
    participant API as AuthService + OutboxListener
    participant DB as PostgreSQL (event_outbox)
    participant Relay as OutboxRelay (Scheduled)
    participant RMQ as RabbitMQ Broker
    participant Consumer as EmailNotificationConsumer
    participant SMTP as SMTP / Mailpit

    Client->>API: POST /api/v1/auth/signup
    API->>DB: BEGIN TX: Insert User + OneTimeToken + OutboxRow(PENDING)
    API->>DB: COMMIT TX
    API-->>Client: 201 Created (Fast response, zero SMTP wait!)

    loop Poll every few seconds
        Relay->>DB: SELECT ... WHERE status='PENDING' AND next_attempt_at <= now()<br/>FOR UPDATE SKIP LOCKED
        Relay->>RMQ: Publish persistent message (eventId = outbox.id)
        alt Broker ACK received
            RMQ-->>Relay: Publisher Confirm (ACK)
            Relay->>DB: UPDATE event_outbox SET status='SENT', payload=NULL, sent_at=now()
        else Broker timeout / error
            Relay->>DB: UPDATE attempts = attempts+1, next_attempt_at = exp_backoff (or status='DEAD' at 10)
        end
    end

    RMQ->>Consumer: Deliver message (At-Least-Once)
    Consumer->>Consumer: Check eventId in Dedupe Cache (1h TTL)
    Consumer->>Consumer: Render Thymeleaf HTML (ar / en)
    Consumer->>SMTP: Send Email
    alt Permanent failure after retries
        Consumer->>RMQ: Reject -> Routed to DLQ (sawt.notifications.email.dlq)
    end
```

### 10.4 Alternatives Considered & Why Rejected

- **Synchronous SMTP inside `@Transactional`:** Blocks HTTP worker threads for seconds, risks exhausting the database connection pool when the mail server is slow, and suffers from the dual-write inconsistency bug.
- **`@Async` Fire-and-Forget Thread without Outbox:** If the JVM restarts or crashes while emails are queued in RAM, all pending verification and password-reset emails are permanently lost.
- **Change Data Capture (Debezium + Kafka):** Operates on the PostgreSQL WAL without polling, but requires deploying Kafka + ZooKeeper/KRaft + Debezium Connect, which is heavy operational overkill when PostgreSQL `SKIP LOCKED` + RabbitMQ handles thousands of notifications per second cleanly.

### 10.5 Trade-offs & Defense Q&A

- **At-Least-Once vs. Exactly-Once Delivery:** Exactly-once email delivery is impossible across an external SMTP server because SMTP does not support distributed two-phase commit (`2PC`). Our combination of Publisher Confirms + `eventId` consumer deduplication eliminates 99.9%+ of duplicates, and in the rare case of a consumer restart right after SMTP send, receiving two identical verification emails is safe because the latest token remains valid.

---

## 11. Mobile Google OIDC Authentication & Account Linking

### 11.1 What It Is

Mobile-native Google Sign-In uses **OpenID Connect (OIDC) ID Tokens** obtained directly on the device (via Android Credential Manager / Google Sign-In SDK) rather than browser-based OAuth2 redirect flows (`oauth2Login()`). The mobile client sends the signed RS256 ID token and `DeviceDto` to `POST /api/v1/auth/google`, and the backend verifies the token locally against Google's JWKS before issuing Sawt's own Access JWT + rotating Refresh Token pair.

### 11.2 Our Decision & Handling Techniques

1. **Local JWKS Signature & Claim Verification (`NimbusGoogleIdTokenVerifier`):**
   - Pins `RS256` against `https://www.googleapis.com/oauth2/v3/certs` (preventing algorithm-confusion attacks).
   - Enforces `exp`/`nbf` timestamps, issuer allow-list (`https://accounts.google.com` and `accounts.google.com`), configured audience (`sawt.auth.google.client-ids`), and `email_verified = true`.
   - Fails closed with `503 GOOGLE_AUTH_NOT_CONFIGURED` if no client IDs are configured.
2. **Account Linking & Pre-Hijacking Protection (`UserService.findOrProvisionGoogleUser`):**
   - **Existing `google_sub`:** Logs into the linked user directly.
   - **Verified email match (`email_verified = true`, `google_sub = NULL`):** Auto-links `google_sub` so the user can sign in with either password or Google.
   - **Unverified email match (`email_verified = false`, `google_sub = NULL`):** Links `google_sub`, marks `email_verified = true`, **clears `password_hash = NULL`**, and invalidates pending `EMAIL_VERIFICATION` tokens so an attacker who pre-registered the email cannot retain password access.
   - **Conflicting `google_sub`:** Rejects with `409 GOOGLE_ACCOUNT_CONFLICT`.
3. **Google-Only Password Reset Guard:** `AuthService.forgotPassword` skips issuing a `PASSWORD_RESET` token when `password_hash == null` while returning the same generic `200 OK` anti-enumeration response.

---

## 12. References

- [RFC 9106: Argon2 Memory-Hard Function for Password Hashing](https://www.rfc-editor.org/rfc/rfc9106.html)
- [RFC 7515: JSON Web Signature (JWS)](https://www.rfc-editor.org/rfc/rfc7515.html) & [RFC 8725: JWT Best Current Practices](https://www.rfc-editor.org/rfc/rfc8725.html)
- [OWASP Top 10:2025](https://owasp.org/Top10/2025/) & [OWASP API Security Top 10:2023](https://owasp.org/API-Security/)
- [OWASP Password Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)
- [OWASP Forgot Password Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Forgot_Password_Cheat_Sheet.html)
- [OWASP Logging Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Logging_Cheat_Sheet.html) & [NIST SP 800-122: Guide to Protecting PII](https://csrc.nist.gov/pubs/sp/800/122/final)
- [Microservices.io: Transactional Outbox Pattern](https://microservices.io/patterns/data/transactional-outbox.html)
- [RabbitMQ Publisher Confirms](https://www.rabbitmq.com/docs/confirms) & [Dead Letter Exchanges](https://www.rabbitmq.com/docs/dlx)
