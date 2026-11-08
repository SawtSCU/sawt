# Infra

`docker-compose.yml` – local stack: PostgreSQL 17, Redis 7, Spring Boot API.

```bash
task compose   # start everything (from the repo root)
task infra     # only Postgres + Redis
task down      # stop (keeps data)
task reset     # stop and delete data volumes
```

Ports (bound to localhost): Postgres 5432, Redis 6379, API 8080. Copy `.env.example` to `.env` to change credentials or ports.
