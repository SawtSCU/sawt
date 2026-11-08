# Sawt – Agent Guidelines & Project Instructions

This file defines the project instructions and rules for AI agents operating in the Sawt codebase. All agents must adhere to the working agreements established in [docs/team-contract.md](./docs/team-contract.md).

---

## About the Project & Goal

**Sawt (صوت)** is an assistive communication system comprising an Android mobile application paired with a wearable smart armband (equipped with an 8-channel sEMG and 6-axis IMU sensor) that translates **Egyptian Sign Language (ESL)** into **spoken Egyptian Arabic** in real-time.

- **Primary Goal**: Empower Deaf and speech-impaired individuals to communicate more independently by translating Egyptian Sign Language into spoken Egyptian Arabic.
- **Key Capabilities**: Real-time sign-to-voice translation, speech-to-text (STT) for replies, and hybrid online/offline translation fallback.

---

## 1. Git Workflow & Branches

- **Never push directly to `main`**: All work must be conducted on dedicated feature or fix branches and merged via Pull Requests.
- **Branch Naming Conventions**:
  - `feature/<name>` or `feat/<name>`: New features (e.g. `feature/auth-login`, `feat/backend-init`).
  - `fix/<name>`: Bug fixes (e.g. `fix/token-expiry`).
  - `chore/<name>`: Build tasks, tooling, or repository scaffolding.
  - `docs/<name>`: Documentation updates.
- **Pull Requests & CI**: All CI linters and test suites must pass before a pull request can be approved and merged.
- **Branching Skill**: An automated branch creation skill is installed at [.agents/skills/git-flow-branch-creator/SKILL.md](./.agents/skills/git-flow-branch-creator/SKILL.md) to inspect changes and generate semantic branch names.

---

## 2. Conventional Commits

All commit messages must strictly adhere to the [Conventional Commits specification](https://www.conventionalcommits.org/en/v1.0.0/) as agreed in the team contract:

- **Format**: `<type>(<optional-scope>): <imperative summary>`
- **Allowed Types**:
  - `feat`: A new user-facing feature.
  - `fix`: A bug fix.
  - `docs`: Documentation-only changes.
  - `refactor`: Code changes that neither fix a bug nor add a feature.
  - `test`: Adding or correcting tests.
  - `chore`: Maintenance tasks, dependencies, build files, taskfiles.
- **Rules**:
  - Use imperative, present-tense verbs ("add", "fix", "update", NOT "added", "fixes", "updated").
  - Do not end the description with a period.
  - An automated skill is installed at [.agents/skills/conventional-commit/SKILL.md](./.agents/skills/conventional-commit/SKILL.md) to inspect staged changes and format commit messages.

---

## 3. Documentation & Diagrams

- **Documentation Root**: Requirements, architecture specifications, and roadmap progress live under `docs/`. Shared API contracts live under `contracts/` (for example, `contracts/openapi.yml`). Keep the API contract there rather than duplicating it in `docs/`.
- **Diagrams as Code**: Architecture, flows, and ER diagrams must be maintained as code/vector assets (Mermaid, Excalidraw, draw.io) rather than bitmap screenshots.
- **Self-Documenting Code**: Whoever builds a feature must document it:
  - What it does
  - How it works and architecture choices
  - How to run and test it

---

## 4. Architecture & Domain Responsibilities

Sawt is an early-stage monorepo skeleton. The app and infrastructure directories are being scaffolded; agents should expect planned components to be implemented over time. Current top-level areas are:

- `apps/android`: Android mobile application.
- `apps/api`: Spring Boot backend API.
- `apps/model-worker`: Python model-serving worker.
- `contracts/`: Shared API contracts and specifications.
- `docs/`: Requirements, architecture, roadmaps, diagrams, and checklists.
- `firmware/`: Wearable-device firmware work.
- `infra/`: Local and deployment infrastructure.
- `libs/`: Shared native libraries, including signal preprocessing.

---

## 5. Backend API Architecture (`apps/api`) – Vertical Slice Architecture

The Spring Boot API (`apps/api`) strictly adheres to **Vertical Slice Architecture** (feature/slice-based packaging) instead of traditional horizontal layered packaging:

- **No Global Layer Dumps**: Never create root-level technical buckets like `com.sawt.controllers`, `com.sawt.services`, `com.sawt.repositories`, or `com.sawt.models`.
- **Feature Slices (`com.sawt.<slice>`)**: Every business domain/capability lives in its own self-contained package cutting across all technical concerns (HTTP/gRPC endpoints, service/command handlers, JPA entities, Spring Data repositories, DTOs, and validation):
  - `com.sawt.auth`: Authentication, token issuance/rotation, password management, OAuth2 integration.
  - `com.sawt.user`: User profiles, onboarding progression, and account state.
  - `com.sawt.sync`: Local-first sync engine, tombstones, and conflict resolution (Phase 2).
  - `com.sawt.translation`: Streaming translation gRPC gateway, session management, and metrics (Phase 3).
  - `com.sawt.speech`: Speech-to-Text and Text-to-Speech endpoints (Phase 4).
  - `com.sawt.backup`: E2EE encrypted backups and consent management (Phase 5).
  - `com.sawt.dictionary`: Sign dictionary and video delivery (Phase 6).
- **Shared Infrastructure (`com.sawt.common`)**: Reserved strictly for cross-cutting technical concerns and shared kernels:
  - `com.sawt.common.security`: Spring Security configuration, JWT filters, authentication entry points.
  - `com.sawt.common.exception`: Global exception handler (`@ControllerAdvice`), standardized `ErrorResponse` envelope.
  - `com.sawt.common.config`: Cross-cutting Spring configs (JPA Auditing, Redis, WebMvc/CORS).
  - `com.sawt.common.audit`: Centralized audit logging infrastructure.
- **Inter-Slice Communication**:
  - High cohesion within each slice, loose coupling between slices.
  - A slice must never reach into another slice's private JPA repositories or internal database entities.
  - Inter-slice coordination must use explicit public service methods, internal Spring application events, or shared IDs.
- **Testing**: Test at the slice level (e.g. slice integration tests using `@WebMvcTest`, `@DataJpaTest`, or full `@SpringBootTest` focused on the feature slice).
