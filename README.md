# Sawt (صوت)

Sawt is an assistive communication project that translates Egyptian Sign Language into spoken Egyptian Arabic using an Android app and a wearable armband with sEMG and IMU sensors. The project aims to help Deaf and speech-impaired people communicate more independently.

## Project structure

- `apps/android/` — Android mobile app
- `apps/api/` — Spring Boot backend API
- `apps/model-worker/` — Python model-serving worker
- `contracts/` — Shared API contracts, including `openapi.yml`
- `docs/` — Product requirements, architecture, roadmaps, and diagrams
- `firmware/` — Wearable firmware
- `infra/` — Local and deployment infrastructure
- `libs/` — Shared native libraries and signal preprocessing

Start with [product requirements](docs/product-requirements.md), [architecture](docs/architecture.md), and [agent guidelines](AGENTS.md).


## Getting started (local development)

Requirements: [Task](https://taskfile.dev), JDK 21 (API), JDK 17 + Android Studio / Android SDK (app), Docker, and Gradle (only once, to generate the wrappers).

```bash
task wrapper   # one time: generates gradlew for apps/api and apps/android
task build     # build everything (API jar + Android debug APK)
task test      # run all tests
task compose   # docker compose up: Postgres + Redis + API  ->  http://localhost:8080/actuator/health
task           # list every task
```

Typical dev loop: `task dev` (starts Postgres + Redis in Docker, runs the API with `bootRun`), then open `apps/android` in Android Studio.

## CI

GitHub Actions (`.github/workflows/`) runs lint, tests and a build for `apps/api` and `apps/android`, each only when its own files change.