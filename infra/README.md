# Infra

`docker-compose.yaml` – local stack: PostgreSQL 17, Redis 7, Mailpit, Spring Boot API.

```bash
task compose   # start everything (from the repo root)
task infra     # only Postgres + Redis + Mailpit
task seed      # seed development users into PostgreSQL
task down      # stop (keeps data)
task reset     # stop and delete data volumes
```

Ports (bound to localhost): Postgres 5432, Redis 6379, Mailpit SMTP 1025, Mailpit UI 8025, API 8080. Copy `.env.example` to `.env` to change credentials or ports.
