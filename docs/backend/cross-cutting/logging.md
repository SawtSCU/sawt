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

**Rule of thumb:** Production defaults to `INFO` (or `WARN` for noisy third-party libraries), with targeted namespace overrides raised temporarily during investigations.

---

## 3. What & Where to Log

### Think in State Transitions

Programs move data from one state to another. Logs capture **critical state transitions**, not every function call or line of code:

- **Capture:** What changed (previous → next state), the relevant entity/operation ID, and _why_ (especially on rejection or failure).
- **Avoid vague messages:** Prefer `"Payment rejected: orderId=123, reason=insufficient_funds"` over `"Error processing request"`.

### Consolidate with Canonical Logs (Wide Events)

- Rather than emitting separate log entries for every minor step of a workflow, aggregate those details into a **single comprehensive log event** emitted when the request or operation completes.
- Canonical logs reduce log volume while preserving all relevant context (outcome, duration, user/entity IDs, error code) in one queryable record.

### Log at the Right Abstraction Layer

Different layers know different things (e.g., HTTP/transport layer knows status codes and routes; business layer knows domain rules and user intent):

- Log at the layer that has enough context to explain the event.
- **Avoid duplicate logging:** A centralized error boundary logs unhandled or propagated errors once; lower layers log only when handling/recovering locally or adding essential domain context.

### Branches, Loops & Swallowed Errors

- **Branches:** Critical workflow branches log the chosen path at `DEBUG` so incident reconstruction is unambiguous.
- **Loops & Batch Jobs:** High-volume loops or scheduled batches emit a summary (total processed, succeeded, failed) or log only individual failures at `WARN`/`ERROR`.
- **Swallowed Errors:** Caught errors handled via a fallback are logged at `WARN` with context explaining the fallback.

---

## 4. Correlation & Structured Context

- **Correlation / Request IDs:** A unique correlation ID is assigned at the system boundary (incoming request, message, or job) and propagated across downstream logs, async workers, and service calls. See [api-gateway.md](api-gateway.md#7-correlation--future-distributed-tracing) for the target architecture that centralizes edge `X-Request-Id` assignment and future W3C `traceparent` / OpenTelemetry tracing across the API Gateway, `apps/api`, and `apps/model-worker`.
- **Standardize Timestamps:** Timestamps appear at the beginning of each record with millisecond granularity in **UTC** (e.g., `yyyy-MM-ddTHH:mm:ss.SSSZ`) to prevent temporal drift across servers.
- **Structured Logging (JSON):** Production emits machine-readable structured JSON (`timestamp`, `level`, `correlationId`, `service`, `userId`, `event`) for reliable filtering, aggregation, and alerting.
- **Lazy / Parameterized Formatting:** Arguments are passed as structured fields or format placeholders rather than eager string concatenation, avoiding formatting overhead for disabled levels.

---

## 5. Security, Privacy & Compliance

- **Zero sensitive data:** Passwords, access/refresh tokens, session IDs, API keys, secrets, payment card numbers, and raw authorization headers are never logged.
- **Mask or omit PII:** Personal identifiable information (such as email addresses or phone numbers) is omitted or passed through **centralized masking** / consistent hashing before logging.
- **Reference IDs for Verbose Errors:** Frequent, detailed, or sensitive error payloads use a simplified template or **error reference code/ID** rather than raw dumps.
- **No full payloads:** Full HTTP request/response bodies are not logged by default.
- **Log injection protection:** User-controlled values (such as correlation headers) are sanitized against control characters (`\r`/`\n`) or safely escaped via JSON encoding.
- **Compliance & retention:** Log retention, access control, and PII minimization align with privacy obligations (e.g., GDPR) so operational logs never outlive data-erasure guarantees.

---

## 6. Output, Volume & Retention

- **Output to `stdout`/`stderr`:** Containerized/orchestrated services write to `stdout`/`stderr` so the platform log collector ships logs to centralized storage without local disk exhaustion or file-locking issues.
- **Bounded log volume:** `INFO` logs stay at ~1–2 meaningful events per unit of work, verbose diagnostics stay at `DEBUG`, and high-throughput paths rely on summaries or sampling.

---

## 7. Spring Boot Strategy & Mapping (`apps/api`)

How these strategies are realized in the Spring Boot API (`com.sawt.*`):

- **Facade & Logger Declaration:** Uses **SLF4J** backed by **Logback** (`spring-boot-starter-logging`), with Lombok's `@Slf4j` and parameterized placeholders (`log.debug("Syncing userId={}, count={}", userId, count)`).
- **Package-Level Granularity:** Log levels are scoped per vertical slice and library in `apps/api/src/main/resources/application.yml` (and profile overrides), keeping `root` at `INFO` and noisy frameworks (`org.springframework`, `org.hibernate`) at `WARN`, with targeted slice overrides (`com.sawt.<slice>: DEBUG`) when investigating.
- **Structured & Console Formatting:** Non-production profiles emit human-readable UTC console logs with `[requestId]`, while production (`prod` profile) emits structured JSON to `stdout`.
- **Correlation (`RequestIdFilter`):** `com.sawt.common.security.RequestIdFilter` sanitizes and binds `X-Request-Id` to SLF4J MDC under `requestId` and clears it in `finally`. Background/async workers (`OutboxRelay`, `OutboxCleanupJob`, `AuditRetentionJob`, `EmailNotificationConsumer`, `ProcessedEmailEventCleanupJob`) propagate a correlation ID explicitly via `RequestIdFilter` MDC helpers. Once fronted by Spring Cloud Gateway ([api-gateway.md](api-gateway.md#7-correlation--future-distributed-tracing)), the gateway owns ingress assignment and `RequestIdFilter` simply binds the forwarded header (and future OpenTelemetry `traceId`/`spanId`).
- **Single Error & Audit Boundaries:**
  - `GlobalExceptionHandler` (`com.sawt.common.exception`) is the centralized error logging boundary (`ApiException` at `WARN`, unexpected `Exception`s at `ERROR` with `requestId`), avoiding duplicate catch-and-rethrow logs in controllers and services.
  - `AuditService` (`com.sawt.common.audit`) isolates security/compliance events (`audit_log`, 90-day retention) from operational logs, and `MaskUtil.email(...)` (`com.sawt.common.mail`) masks PII before logging.
- **Actuator Exposure:** `management.endpoints.web.exposure.include` is restricted to `health,info` so runtime logger controls (`/actuator/loggers`) are not publicly exposed.
