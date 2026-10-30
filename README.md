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
