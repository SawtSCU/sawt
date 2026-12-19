# API Gateway & Edge Cross-Cutting Concerns

---

## 1. Problem Statement & Why an API Gateway

- **Duplication across runtimes:** Exposing `apps/model-worker` (Python / FastAPI) directly to mobile clients would force re-implementing RS256 JWKS verification, active-user revocation checks, rate limiting, `X-Request-Id` sanitization, and uniform `ErrorResponse` envelopes in Python.
- **Single-instance state:** `RateLimitFilter` and `PostAuthRateLimitFilter` store Bucket4j token buckets in local `ConcurrentHashMap` instances. Scaling `apps/api` to multiple replicas silently multiplies effective rate limits by the replica count.
- **Inconsistent tracing boundary:** Without a single ingress proxy, correlation IDs and future W3C `traceparent` headers must be initialized separately by each service.
- **Unnecessary database coupling on hot paths:** `ActiveUserFilter` checks account status against PostgreSQL on authenticated requests, and rate-limit rejections write directly to `audit_log` synchronously.

### Why Spring Cloud Gateway

| Criterion                       | Spring Cloud Gateway                                      | Kong / APISIX                          | Traefik / Envoy                       |
| :------------------------------ | :-------------------------------------------------------- | :------------------------------------- | :------------------------------------ |
| **Team & Stack Fit**            | Java 21 / Spring ecosystem (same toolchain as `apps/api`) | Lua/Nginx plugin ecosystem             | Go/C++ config + external auth service |
| **RS256 JWKS JWT**              | Native `spring-boot-starter-oauth2-resource-server`       | Built-in plugin (commercial/OSS tiers) | Requires `ForwardAuth` / `ext_authz`  |
| **Redis Rate Limiting**         | Native `RequestRateLimiter` (Redis Lua token bucket)      | Built-in Redis plugin                  | Separate rate-limit service           |
| **FastAPI WebSockets**          | Native reactive WebFlux/Netty WS proxying                 | Supported                              | Supported                             |
| **OpenTelemetry Tracing**       | Native Micrometer Tracing + OTel bridge                   | Plugin-based                           | Built-in                              |
| **Custom Sawt `ErrorResponse`** | First-class Java filter/error handler                     | Custom Lua/plugin templating           | Custom response middleware            |

---

## 2. Target System Topology & Request Lifecycle

### Topology

```mermaid
flowchart LR
    Client["Android Client"] -->|"HTTPS / WSS\nBearer JWT + X-Request-Id"| GW["API Gateway\n(Spring Cloud Gateway :8080)"]
    GW -->|"Rate Limit & Revocation"| Redis[("Redis 7")]
    GW -->|"JWKS Sync (cached)"| API["Spring Boot API\n(apps/api, internal)"]
    GW -->|"HTTP + X-User-Id + X-Gateway-Auth\n+ X-Request-Id + traceparent"| API
    GW -->|"HTTP / WS + X-User-Id + X-Gateway-Auth\n+ X-Request-Id + traceparent"| Worker["FastAPI Model Worker\n(apps/model-worker, internal)"]
    GW -.->|"Async Security Events"| MQ[("RabbitMQ")]
    MQ -.->|"Persist audit_log"| API
    PowerSync["PowerSync Service"] -->|"JWKS Sync"| API
```

- Only the **API Gateway** binds to the public ingress port.
- `apps/api` and `apps/model-worker` live exclusively on the private Docker/VPC network and reject requests missing valid gateway trust credentials.
- PowerSync continues to fetch `/.well-known/jwks.json` directly from `apps/api` over the internal network (or through a public gateway route if deployed separately).

### Authenticated Request Lifecycle

```mermaid
sequenceDiagram
    autonumber
    participant C as Android Client
    participant GW as API Gateway
    participant R as Redis 7
    participant U as Upstream (apps/api or model-worker)

    C->>GW: HTTP/WS Request (Authorization: Bearer JWT, optional X-Request-Id)
    GW->>GW: Strip client X-User-Id, X-Gateway-Auth, untrusted X-Forwarded-*
    GW->>GW: Assign/sanitize X-Request-Id & start/propagate W3C traceparent
    alt Public auth route
        GW->>R: Check IP token bucket (auth capacity/refill)
        R-->>GW: Allowed / Denied (429 + Retry-After)
    else Protected route
        GW->>GW: Verify RS256 JWT signature (cached JWKS), iss, aud, nbf, exp
        GW->>R: EXISTS revoked:user:{sub}
        alt Key exists or Redis unreachable (fail-closed)
            R-->>GW: Revoked / Error
            GW-->>C: 401 UNAUTHORIZED (ErrorResponse)
        else User active
            R-->>GW: Not revoked
            GW->>R: Check per-user token bucket (policy for route)
            R-->>GW: Allowed / Denied (429 + Retry-After)
        end
    end
    GW->>GW: Inject X-User-Id (sub) and X-Gateway-Auth
    GW->>U: Forward request + X-Request-Id + traceparent
    U->>U: Verify X-Gateway-Auth & resolve userId from X-User-Id
    U-->>GW: Upstream response
    GW-->>C: Response with X-Request-Id header
```

---

## 3. Responsibility Matrix

| Concern | API Gateway | `apps/api` |
| :--- | :--- | :--- |
| **Authentication & Token Issuance** | — | Signup, login, OAuth, refresh rotation, password reset, email verification, JWT signing & JWKS |
| **JWT Verification & Revocation** | Validate access JWTs and reject revoked users | Mark/clear user revocation state on deletion/cancellation |
| **Authorization** | Route-level access (public vs. authenticated, deny unmapped) | Resource/row-level rules and step-up checks |
| **Rate Limiting** | IP-based and per-user limits across all routes | — |
| **Client IP & Payload Caps** | Trusted client IP resolution and edge body-size limits | — |
| **Request Correlation & Tracing** | Assign/sanitize `X-Request-Id` and root trace context | Propagate IDs and trace context downstream |
| **Error Responses & Auditing** | Uniform edge error envelopes; emit breach events | Domain errors and persistent security audit log |

---

## 4. Route & Policy Matrix

Unmapped routes are **denied by default** (fail-closed, returning `404`/`403` in the standard `ErrorResponse` envelope).

| Route Pattern                                                                                                    | Method / Protocol  | Upstream            | Auth     | Rate Limit Policy                                   | Payload Cap                             |
| :--------------------------------------------------------------------------------------------------------------- | :----------------- | :------------------ | :------- | :-------------------------------------------------- | :-------------------------------------- |
| `/actuator/health`, `/actuator/info`                                                                             | `GET` HTTP         | Gateway / internal  | Public   | None                                                | Default                                 |
| `/.well-known/jwks.json`                                                                                         | `GET` HTTP         | `apps/api`          | Public   | Optional soft IP limit                              | Default                                 |
| `/api/v1/auth/signup`, `login`, `google`, `refresh`, `forgot-password`, `resend-verification`, `cancel-deletion` | `POST` HTTP        | `apps/api`          | Public   | **IP:** 10 req / 60s                                | Default                                 |
| `/api/v1/auth/verify-email`, `reset-password`                                                                    | `POST` HTTP        | `apps/api`          | Public   | Optional soft IP limit                              | Default                                 |
| `/api/v1/auth/logout`                                                                                            | `POST` HTTP        | `apps/api`          | **JWT**  | Per-user default                                    | Default                                 |
| `/api/v1/me`, `/api/v1/users/me/onboarding-profile`                                                              | `GET`/`PATCH` HTTP | `apps/api`          | **JWT**  | Per-user default                                    | Default                                 |
| `/api/v1/users/me`                                                                                               | `DELETE` HTTP      | `apps/api`          | **JWT**  | **User:** 3 req / 3600s                             | Default                                 |
| `/api/v1/sync/upload`                                                                                            | `POST` HTTP        | `apps/api`          | **JWT**  | **User:** 60 req / 60s                              | **256 KB** (`413 SYNC_BATCH_TOO_LARGE`) |
| `/api/v1/translation/**` _(target Phase 3)_                                                                      | HTTP / `WS`        | `apps/model-worker` | **JWT**  | **User:** starter 30 req / 60s (tune per benchmark) | Route-specific                          |
| `/api/v1/speech/**` _(target Phase 4)_                                                                           | HTTP / `WS`        | `apps/model-worker` | **JWT**  | **User:** starter 30 req / 60s (tune per benchmark) | Route-specific                          |
| `/swagger-ui/**`, `/v3/api-docs/**`                                                                              | `GET` HTTP         | `apps/api`          | Dev-only | Disabled in `prod`                                  | Default                                 |
| `/**` _(catch-all)_                                                                                              | Any                | —                   | —        | —                                                   | **Fail-closed (`deny`)**                |

---

## 5. Edge Authentication, Revocation & Identity Propagation

### JWKS Verification (Gateway)

- Gateway configures `spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://api:8080/.well-known/jwks.json`.
- Pins signature verification strictly to `RS256` (rejecting `none` and unexpected algorithms).
- Validates:
  - `iss` equals `JWT_ISSUER` (`sawt-api`)
  - `aud` contains `JWT_AUDIENCE` (`sawt-clients`)
  - `nbf` and `exp` timestamps (standard clock skew allowance)
- Supports zero-downtime key rotation via JWT `kid` header matching the JWK Set.

### Active-User Revocation via Redis

To replace `ActiveUserFilter`'s database lookup on every request while preserving immediate revocation for unexpired 15-minute JWTs:

- **Redis key:** `revoked:user:<userId>` (value: `"1"` or reason code)
- **TTL:** `JWT_ACCESS_TTL` (`900` seconds / 15 minutes) — matches the maximum lifetime of an already-issued access token.
- **Write path (`apps/api`):**
  - On `DELETE /api/v1/users/me` (transition to `PENDING_DELETION`) and on hard erasure: `SET revoked:user:<userId> "1" EX 900`.
  - On `POST /api/v1/auth/cancel-deletion` (restoration to `ACTIVE`): `DEL revoked:user:<userId>`.
- **Read path (Gateway):**
  - After JWT signature validation, execute `EXISTS revoked:user:{sub}`.
  - If the key exists → return `401 UNAUTHORIZED` with message `"Account is no longer active."`.
  - **Fail-closed:** If Redis is unreachable or times out, reject authenticated requests rather than silently allowing revoked users through.

### Downstream Trust Contract

1. **Ingress sanitization:** Before any routing filter runs, the Gateway unconditionally strips client-supplied `X-User-Id`, `X-Gateway-Auth`, and untrusted `X-Forwarded-*` headers.
2. **Header injection:** For authenticated routes, the Gateway sets:
   - `X-User-Id: <jwt.sub UUID>`
   - `X-Gateway-Auth: <shared-secret or HMAC signature>` (rotated via environment/secret manager)
3. **Downstream verification:**
   - **Spring Boot (`apps/api`):** A lightweight `GatewayTrustFilter` verifies `X-Gateway-Auth` in constant time (`MessageDigest.isEqual`), rejects requests without it (except internal `/.well-known/jwks.json` and `/actuator/health`), and populates a minimal authenticated principal from `X-User-Id`.
   - **FastAPI (`apps/model-worker`):** A shared dependency `Depends(get_current_user)` verifies `X-Gateway-Auth` via `hmac.compare_digest` and parses `X-User-Id` as a `UUID` (returning `401` if invalid or missing).
4. **Network isolation:** Neither `apps/api` nor `apps/model-worker` exposes ports outside the private container/VPC network in production.

---

## 6. Distributed Rate Limiting (Redis)

### Migration from In-Memory Bucket4j

- **Current:** Local `ConcurrentHashMap<String, Bucket>` per `apps/api` instance.
- **Target:** Spring Cloud Gateway `RequestRateLimiter` backed by **Redis 7** (already present in `infra/docker-compose.yaml`) using atomic Redis Lua token-bucket execution.

### Preserved Limits & Key Schemas

| Policy                                     | Scope              | Key Pattern                       | Capacity / Refill |
| :----------------------------------------- | :----------------- | :-------------------------------- | :---------------- |
| Auth endpoints                             | Client IP + path   | `rl:ip:{clientIp}:{path}`         | 10 tokens / 60s   |
| Sync upload (`POST /api/v1/sync/upload`)   | Authenticated user | `rl:user:{userId}:SYNC_UPLOAD`    | 60 tokens / 60s   |
| Account delete (`DELETE /api/v1/users/me`) | Authenticated user | `rl:user:{userId}:ACCOUNT_DELETE` | 3 tokens / 3600s  |
| FastAPI inference / speech _(starter)_     | Authenticated user | `rl:user:{userId}:MODEL_INFER`    | 30 tokens / 60s   |

### Rejection Response & Audit Trail

- Exceeded limits return HTTP `429 Too Many Requests` with:
  - `Retry-After` header (whole seconds until next token refill, minimum `1`)
  - Body: `{"code":"RATE_LIMITED","message":"Too many requests. Please try again later.","requestId":"..."}`
- **No direct Postgres dependency in Gateway:** Instead of calling `AuditService.logIndependent(...)` synchronously, the Gateway emits a structured security log line and optionally publishes a lightweight `RATE_LIMIT_EXCEEDED` event to **RabbitMQ**, consumed asynchronously by `apps/api` to persist into `audit_log`.

---

## 7. Correlation & Future Distributed Tracing

### Phase A: Correlation IDs (`X-Request-Id`) — Immediate

- The Gateway generates or sanitizes `X-Request-Id` at ingress (rejecting/stripping control characters `\r`/`\n` per [logging.md §5](logging.md#5-security-privacy--compliance)).
- Echoes `X-Request-Id` in every client response (including Gateway-generated `401`/`429`/`413` errors).
- Forwards `X-Request-Id` to both upstreams:
  - **`apps/api`:** Existing `RequestIdFilter` reads the forwarded header and binds it to SLF4J MDC under `requestId`.
  - **`apps/model-worker`:** FastAPI middleware reads `X-Request-Id` and binds it to a Python `contextvars.ContextVar` included in every structured JSON log line.

### Phase B: Distributed Tracing (OpenTelemetry) — Future

When end-to-end latency profiling across Gateway → `apps/api` → `apps/model-worker` → RabbitMQ is needed:

- **Standard:** W3C Trace Context (`traceparent` and `tracestate` headers).
- **Gateway & `apps/api`:** Micrometer Tracing with OpenTelemetry bridge (`micrometer-tracing-bridge-otel` + `opentelemetry-exporter-otlp`), exporting spans over OTLP/gRPC to a collector/backend (e.g., Grafana Tempo or Jaeger).
- **`apps/model-worker`:** `opentelemetry-instrumentation-fastapi` + `opentelemetry-exporter-otlp` to automatically continue the incoming `traceparent` span and record model inference latency as child spans.
- **Async boundaries:** Include `traceparent` in RabbitMQ message headers produced by `OutboxRelay` so email/audit consumers attach to the originating trace.
- **Log correlation:** Include `traceId` and `spanId` alongside `requestId` in structured JSON logs in all three services.

---

## 8. Standardized Edge Error Contract

All Gateway-originated errors must conform to Sawt's existing `ErrorResponse` envelope (`code`, `message`, `requestId`) so mobile clients use a single error parser regardless of which tier rejected the request:

| HTTP Status             | `code`                 | Trigger                                                              |
| :---------------------- | :--------------------- | :------------------------------------------------------------------- |
| `401 Unauthorized`      | `UNAUTHORIZED`         | Missing/invalid/expired JWT, or user present in `revoked:user:{sub}` |
| `403 Forbidden`         | `FORBIDDEN`            | Disallowed route or missing internal trust header on upstream        |
| `413 Content Too Large` | `SYNC_BATCH_TOO_LARGE` | `POST /api/v1/sync/upload` body exceeds 256 KB                       |
| `429 Too Many Requests` | `RATE_LIMITED`         | IP or per-user Redis rate limit exceeded (includes `Retry-After`)    |
| `502 Bad Gateway`       | `UPSTREAM_UNAVAILABLE` | Upstream returned invalid response / connection refused              |
| `504 Gateway Timeout`   | `UPSTREAM_TIMEOUT`     | Upstream exceeded route timeout                                      |

---

## 9. Phased Migration Roadmap (Strangler Fig)

| Stage                                  | Scope                                                                                                                                                                                                                                 | Verification / Exit Criteria                                                                                                                                                                                                   | Rollback                                                                                       |
| :------------------------------------- | :------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | :----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | :--------------------------------------------------------------------------------------------- |
| **Stage 0: Edge Pass-Through**         | Scaffold `apps/gateway` (Spring Cloud Gateway) and add to `infra/docker-compose.yaml`; route `/api/v1/**` → `apps/api` and model routes → `apps/model-worker`; enforce `X-Request-Id` sanitization.                                   | All existing `apps/api` integration tests pass through Gateway port; `X-Request-Id` echoed in responses and logged in both upstreams.                                                                                          | Point clients back to `apps/api` directly.                                                     |
| **Stage 1: Distributed Rate Limiting** | Enable Redis rate limiting in Gateway for auth, sync upload, account delete, and model routes; emit async breach events / structured logs.                                                                                            | 429 + `Retry-After` + `ErrorResponse` verified across multiple `apps/api` replicas; disable `sawt.rate-limit.enabled` in `apps/api` and remove `RateLimitFilter` / `PostAuthRateLimitFilter`.                                  | Re-enable `sawt.rate-limit.enabled=true` in `apps/api`.                                        |
| **Stage 2: Edge Auth & Revocation**    | Enable Gateway RS256 JWKS verification + Redis `revoked:user:{sub}` check; add Redis revocation writes in `apps/api` on deletion/cancellation; deploy `GatewayTrustFilter` (`apps/api`) and `get_current_user` (`apps/model-worker`). | Unexpired JWT for `PENDING_DELETION` user rejected with `401` at Gateway; direct upstream requests without `X-Gateway-Auth` rejected; retire `ActiveUserFilter` and downstream JWT decoding (keep `JwtService` issuer & JWKS). | Revert Gateway auth filter to pass-through and re-enable `oauth2ResourceServer` in `apps/api`. |
| **Stage 3: OpenTelemetry Tracing**     | Add Micrometer/OTel OTLP exporter to Gateway and `apps/api`, and `opentelemetry-instrumentation-fastapi` to `apps/model-worker`; propagate `traceparent` over HTTP/WS/RabbitMQ.                                                       | Single end-to-end trace visible in Tempo/Jaeger spanning Gateway → upstream → DB/worker.                                                                                                                                       | Disable OTLP export via env var (zero impact on request handling).                             |

---

## 10. Architectural Decisions & Trade-offs

1. **Spring Cloud Gateway over Kong/Traefik/Envoy:** Keeps the entire control plane in Java 21 / Spring with native `ErrorResponse` serialization, JWKS verification, Redis rate limiting, and Micrometer tracing—avoiding introducing a second edge runtime or Lua plugins. _Trade-off:_ Slightly higher JVM memory footprint than Envoy/Traefik, acceptable for Sawt's deployment scale.
2. **Redis revocation set (`revoked:user:{sub}`) over per-request DB/API introspection:** Preserves immediate revocation for 15-minute access tokens without adding a synchronous HTTP hop or PostgreSQL query to every request in both `apps/api` and `apps/model-worker`. _Trade-off:_ Requires fail-closed handling when Redis is unavailable.
3. **Edge JWT validation + `X-User-Id` + `X-Gateway-Auth` over double JWT validation:** Eliminates redundant RSA verification and JWKS caching inside FastAPI while preventing spoofing via header stripping, shared secret verification, and private network isolation. _Trade-off:_ Compromised internal network requires rotating `X-Gateway-Auth` promptly.
4. **Keep JWT issuance & `/.well-known/jwks.json` in `apps/api`:** Authentication flows are tightly coupled to `users`, Argon2id credentials, refresh token rotation families, and one-time tokens in PostgreSQL. Moving only _verification_ to the Gateway preserves clean vertical slice boundaries.
