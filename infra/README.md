# Infra

`docker-compose.yaml` – local stack: PostgreSQL 17, Redis 7, Mailpit, RabbitMQ 4 (management), Spring Boot API.

```bash
task compose   # start everything (from the repo root)
task infra     # only Postgres + Redis + Mailpit + RabbitMQ
task seed      # seed development users into PostgreSQL
task down      # stop (keeps data)
task reset     # stop and delete data volumes
```

Ports (bound to localhost): Postgres 5432, Redis 6379, Mailpit SMTP 1025, Mailpit UI 8025, RabbitMQ AMQP 5672, RabbitMQ Management UI 15672, API 8080. Copy `.env.example` to `.env` to change credentials or ports.

## Notification Flow

Transactional emails (`EMAIL_VERIFICATION`, `PASSWORD_RESET`) use a **transactional outbox → RabbitMQ → SMTP** pipeline:

1. `AuthService` publishes a `NotificationRequested` Spring event inside its transaction.
2. `OutboxEventListener` (`BEFORE_COMMIT`) persists a `PENDING` row in `event_outbox`.
3. `OutboxRelay` polls due rows (`SKIP LOCKED`), publishes to exchange `sawt.notifications` (routing key `email.<type>`) with publisher confirms, and nulls `payload` once `SENT` (exponential backoff on failure, `DEAD` after 6 attempts).
4. `EmailNotificationConsumer` reads `notifications.email`, deduplicates by `eventId`, renders Thymeleaf `ar`/`en` HTML+text templates, and sends via `MailSender` (`SmtpMailSender`). Permanent failures or exhausted retries route to `notifications.email.dlq`.

### Environment Variables
- **Broker:** `RABBIT_HOST`, `RABBIT_PORT`, `RABBIT_USER`, `RABBIT_PASSWORD`
- **SMTP:** `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_SMTP_AUTH`, `MAIL_STARTTLS`, `MAIL_FROM`
- **Switches (microservice extraction):** `NOTIFICATION_BROKER_ENABLED`, `NOTIFICATION_RELAY_ENABLED`, `NOTIFICATION_CONSUMER_ENABLED`

### Inspecting & Testing
- **Mailpit UI:** `http://localhost:8025` (captures all dev emails)
- **RabbitMQ Management UI:** `http://localhost:15672` (default `sawt` / `sawt`) — inspect `notifications.email` and `notifications.email.dlq`
- **Automated tests:** `.\gradlew :apps:api:test` (runs unit, slice, and `NotificationFlowIT` with Testcontainers RabbitMQ when Docker is available)
