# Logging Strategies & Best Practices

A framework-agnostic guide to designing useful, secure, and maintainable logs.  
**Core goal:** Make production behavior explainable—produce concise, contextual evidence of important events and state transitions at a volume your infrastructure can sustain.

---

## 1. Operational Logs vs. Security Audit Logs

Keep these two concerns separate:

- **Operational / Application Logs:** Ephemeral diagnostic records for debugging, tracing execution paths, and monitoring system health.
- **Security Audit Logs:** Immutable, structured compliance records (e.g., logins, permission changes, account erasure) persisted in dedicated storage with explicit retention policies. Never treat application logs as a substitute for a security audit trail.

---

## 2. Log Levels

Use levels deliberately to separate signal from noise:

| Level   | When to use                                                                                                                                                                                       |
| :------ | :------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `ERROR` | Unexpected failures that require investigation or intervention (unhandled exceptions, failed background jobs after retries, broken downstream dependencies). Always attach the error/stack trace. |
| `WARN`  | Recoverable or unexpected-but-handled conditions (client/validation rejections, retryable network hiccups, fallback paths, swallowed non-fatal errors).                                           |
| `INFO`  | Meaningful lifecycle milestones and key business state transitions (service startup/shutdown, batch job summary, completed workflow step).                                                        |
| `DEBUG` | Detailed diagnostic context for development or targeted troubleshooting (branch decisions, payload summaries, conflict resolution details).                                                       |
| `TRACE` | High-volume, step-by-step or wire-level diagnostics. Never leave enabled continuously in production.                                                                                              |

**Rule of thumb:** Production should default to `INFO` (or `WARN` for noisy third-party libraries), with the ability to raise specific modules/namespaces temporarily during an investigation.

---

## 3. What & Where to Log

### Think in State Transitions

Programs move data from one state to another. Log **critical state transitions**, not every function call or line of code:

- **Capture:** What changed (previous → next state), the relevant entity/operation ID, and _why_ (especially on rejection or failure).
- **Avoid vague messages:** Prefer `"Payment rejected: orderId=123, reason=insufficient_funds"` over `"Error processing request"`.

### Consolidate with Canonical Logs (Wide Events)

- Instead of emitting separate log entries for every minor step of a workflow (e.g., starting auth, checking credentials, verified), aggregate those details into a **single comprehensive log event** emitted when the request or operation completes.
- Canonical logs cut log volume dramatically while giving you all relevant context (outcome, duration, user/entity IDs, error code) in one queryable record.

### Log at the Right Abstraction Layer

Different layers know different things (e.g., HTTP/transport layer knows status codes and routes; business layer knows domain rules and user intent):

- Log at the layer that has enough context to explain the event.
- **Avoid duplicate logging:** Do not log an error in a lower-level helper, rethrow it, and log the exact same error again at the top-level handler. Let a centralized error boundary log unhandled or propagated errors once, and log in lower layers only when handling/recovering locally or adding essential domain context.

### Branches, Loops & Swallowed Errors

- **Branches:** When a critical workflow branches, logging the chosen path (usually at `DEBUG`) makes it clear which branch executed when reconstructing an incident.
- **Loops & Batch Jobs:** Never log every iteration at `INFO` in high-volume loops or scheduled batches. Log a summary (e.g., total processed, succeeded, failed) or log only individual failures at `WARN`/`ERROR`.
- **Swallowed Errors:** If an error is caught and intentionally ignored or handled via a fallback, never discard it silently—log at `WARN` with enough context to explain the fallback.

---

## 4. Correlation & Structured Context

- **Correlation / Request IDs:** Assign a unique correlation ID at the system boundary (e.g., incoming request, message, or job) and propagate it across all downstream logs, async workers, and service calls so every log line for a single operation can be traced together.
- **Standardize Timestamps:** Always place timestamps at the beginning of the log record using high granularity (milliseconds or microseconds) to sequence events accurately. Standardize on **UTC** or include an explicit timezone offset (e.g., `yyyy-MM-ddTHH:mm:ss.SSSZ`) to prevent temporal drift across distributed servers.
- **Structured Logging (JSON):** In production, emit machine-readable structured logs (commonly JSON) rather than unstructured plain text. Structured fields (`timestamp`, `level`, `correlationId`, `service`, `userId`, `event`) make filtering, aggregation, and alerting reliable in centralized log platforms without fragile text parsing.
- **Lazy / Parameterized Formatting:** Always pass arguments as structured fields or format placeholders rather than eager string concatenation, so disabled log levels (like `DEBUG` in production) incur zero formatting overhead.

---

## 5. Security, Privacy & Compliance

- **Never log sensitive data:** Never log passwords, access/refresh tokens, session IDs, API keys, secrets, payment card numbers, or raw authorization headers.
- **Mask or omit PII:** Avoid logging personal identifiable information (PII). When an identifier is needed for troubleshooting (e.g., email address, phone number), apply **centralized masking** or consistent hashing before logging.
- **Use Reference IDs for Verbose Errors:** For frequent, highly detailed, or sensitive error payloads (such as complex database stack traces or vulnerability reports), log a simplified template or **error reference code/ID** instead of the full raw dump. This reduces disk I/O and storage overhead while keeping sensitive internal details hidden from unauthorized log viewers.
- **Avoid full bodies:** Do not log full HTTP request/response bodies or raw payloads by default—they frequently contain credentials, tokens, or PII.
- **Prevent log injection:** Sanitize user-controlled input before writing it to logs (especially newline characters `\r`/`\n` that can forge log entries), or rely on JSON encoding, which escapes control characters automatically.
- **Compliance & retention:** Align log retention, access control, and PII minimization with applicable privacy regulations (such as GDPR). Ensure logs do not outlive data-erasure obligations by keeping PII out of operational logs in the first place.

---

## 6. Output, Volume & Retention

- **Log to `stdout`/`stderr`, not files:** In containerized or orchestrated environments (Docker, Kubernetes), write logs to `stdout`/`stderr` and let the platform's log collector (e.g., Fluent Bit, Promtail, CloudWatch agent) ship them to a centralized store. This avoids local disk exhaustion and file-locking issues.
- **Control log volume:** Log volume scales with traffic (`logs = X * requests + constants`). Keep `INFO` logs to ~1–2 meaningful events per unit of work, push verbose diagnostics to `DEBUG`, and use sampling on very high-throughput paths.

---

## 7. Quick Pre-Merge Checklist

- [ ] Logs capture meaningful state transitions and context, not noisy function-entry spam.
- [ ] Errors are logged once at the layer with sufficient context (no duplicate catch-and-rethrow logs, no silently swallowed exceptions).
- [ ] Correlation IDs are present across both synchronous requests and async/background work.
- [ ] Structured fields or parameterized placeholders are used instead of string concatenation.
- [ ] No secrets, tokens, passwords, full payloads, or unmasked PII appear in log output; user input is safe against log injection.
- [ ] High-volume loops/batches log summaries or `DEBUG` details rather than per-item `INFO`.
- [ ] Output goes to `stdout`/`stderr` (or has bounded rotation/retention if file-based).

---

## 8. Spring Boot Specific Usage & Configuration (`apps/api`)

How the principles above map to the Spring Boot API (`com.sawt.*`):

- **Framework & Logger Declaration:** Spring Boot uses **SLF4J** as the logging facade and **Logback** by default (`spring-boot-starter-logging`). Use Lombok's `@Slf4j` on classes and parameterized placeholders (`log.debug("Syncing userId={}, count={}", userId, count)`).
- **Package-Level Configuration (`application.yml`):** Configure log levels per vertical slice or profile in `apps/api/src/main/resources/application.yml` (or `application-<profile>.yml`):
  ```yaml
  logging:
    level:
      root: INFO
      com.sawt.auth: DEBUG # Temporarily raise a slice while debugging
      org.springframework: WARN
      org.hibernate.SQL: DEBUG # Local dev only
  ```
- **Advanced Logback Config (`logback-spring.xml`):** Add `logback-spring.xml` when you need profile-specific `<springProfile>` blocks, structured JSON encoders for production, custom console patterns (e.g., `%X{requestId}`), or `SizeAndTimeBasedRollingPolicy` (`maxHistory`, `totalSizeCap`) if file output is ever required.
- **MDC Correlation (`RequestIdFilter`):** `com.sawt.common.security.RequestIdFilter` binds `X-Request-Id` to SLF4J MDC under `requestId` and clears it in `finally`.
  - Include `%X{requestId}` in `logging.pattern.console` (or `logback-spring.xml`) so every HTTP log line prints it automatically.
  - Background/async workers (`OutboxRelay`, `OutboxCleanupJob`, `AuditRetentionJob`, `EmailNotificationConsumer`) run outside the HTTP filter chain, so propagate a correlation ID explicitly or use `RequestIdFilter.getCurrentRequestId()`.
- **Centralized Error & Audit Boundaries:**
  - `GlobalExceptionHandler` (`com.sawt.common.exception`) already logs `ApiException` at `WARN` and unexpected `Exception`s at `ERROR` with `requestId`—do not duplicate those logs in controllers or services before rethrowing.
  - Use `AuditService` (`com.sawt.common.audit`) for security/compliance events (`audit_log`, 90-day retention) and `MaskUtil.email(...)` (`com.sawt.common.mail`) when masking user emails in logs.
- **Runtime Log Level Changes (Actuator):** `application.yml` currently exposes `management.endpoints.web.exposure.include: health,info`. If you expose `loggers` later (`POST /actuator/loggers/com.sawt.<slice>`), restrict and authenticate the endpoint so it is never publicly accessible.
