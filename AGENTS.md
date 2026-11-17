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

- **Documentation Root**: Requirements, architecture specifications, and roadmap progress live under `docs/`. Shared API and event contracts live under `contracts/` (`contracts/openapi.yml`, `contracts/events/`). Keep API contracts there rather than duplicating them in `docs/`, and keep `contracts/openapi.yml` in sync when adding or modifying HTTP endpoints.
- **Backend Docs Structure (`docs/backend/`)**: Keep each file strictly within its single responsibility to avoid duplication:
  - `docs/backend/backend-roadmap.md`: Master 6-phase overview and phase-level architectural defense rationale.
  - `docs/backend/tasks.md`: Cross-team task tracker (Mobile, DevOps, and links to per-phase backend checklists).
  - `docs/backend/v<N>/`: Per-phase documentation (`design.md` for package layout, endpoint index, phase-delta ERD, and index specs; `decisions-and-flows.md` for numbered engineering decisions, rejected alternatives, trade-offs, and Mermaid sequence/state diagrams; `checklist.md` for implementation and verification status).
- **Diagrams as Code**: Architecture, flows, and ER diagrams must be maintained as code/vector assets (Mermaid, Excalidraw, draw.io) rather than bitmap screenshots.
- **Self-Documenting Code**: Whoever builds a feature must document it:
  - What it does
  - How it works and architecture choices
  - How to run and test it
- **Function & Code Comments**:
  - **Where to add doc comments**: Document public cross-slice APIs/interfaces and functions with non-obvious contracts or side effects (e.g., `REQUIRES_NEW` transactions, fail-closed behavior, token rotation, rate limits, redaction). Skip redundant comments on trivial CRUD queries, DTOs, or REST controllers already covered by `contracts/openapi.yml`.
  - **What to include**: State what the function does and key behavioral guarantees (transactionality, idempotency, thrown exceptions) in the first sentence; only add `@param`/`@return` tags for non-obvious constraints or units.
  - **Inline comments & hygiene**: Use `//` to explain *why* (not *what*), keep Javadoc syntax valid (`-Xlint:all`), and update or remove comments whenever behavior changes.

---

## 4. Architecture & Domain Responsibilities

Sawt is a monorepo with active backend/infrastructure development and scaffolded client/worker modules:

- `apps/android`: Android mobile application (Gradle module scaffolded).
- `apps/api`: Spring Boot backend API (Java 21, Gradle).
- `apps/model-worker`: Python model-serving worker (placeholder).
- `contracts/`: Shared API contracts (`openapi.yml`) and event schemas (`events/`).
- `docs/`: Requirements, architecture, roadmaps, diagrams, and checklists.
- `firmware/`: Wearable-device firmware work.
- `infra/`: Local and deployment infrastructure (`docker-compose.yaml` with Postgres, Redis, Mailpit, and RabbitMQ).
- `libs/`: Shared native libraries, including signal preprocessing.

---

## 5. Backend API Architecture (`apps/api`) – Vertical Slice Architecture

The Spring Boot API (`apps/api`) strictly adheres to **Vertical Slice Architecture** (feature/slice-based packaging) instead of traditional horizontal layered packaging:

- **No Global Layer Dumps**: Never create root-level technical buckets like `com.sawt.controllers`, `com.sawt.services`, `com.sawt.repositories`, or `com.sawt.models`.
- **Feature Slices (`com.sawt.<slice>`)**: Every business domain/capability lives in its own self-contained package cutting across all technical concerns (HTTP/gRPC endpoints, service/command handlers, JPA entities, Spring Data repositories, DTOs, and validation):
  - `com.sawt.auth`: Authentication, token issuance/rotation, password management, email verification (Phase 1).
  - `com.sawt.user`: User profiles, device registration, onboarding progression, and account state (Phase 1).
  - `com.sawt.sync`: Local-first LWW sync engine, tombstones, and conflict resolution (Phase 2).
  - `com.sawt.account`: Data portability export (`ExportContributor`) and staged GDPR account erasure (`ErasureStep`) (Phase 2).
  - `com.sawt.translation`: Streaming translation gRPC gateway, session management, and metrics (Phase 3).
  - `com.sawt.speech` & `com.sawt.model`: Speech-to-Text / Text-to-Speech endpoints and signed model manifest delivery (Phase 4).
  - `com.sawt.backup` & `com.sawt.consent`: E2EE encrypted backups and training consent management (Phase 5).
  - `com.sawt.dictionary`, `com.sawt.call`, & `com.sawt.notification`: Sign dictionary, live in-call streaming, and FCM push (Phase 6).
- **Shared Infrastructure (`com.sawt.common`)**: Reserved strictly for cross-cutting technical concerns and shared kernels:
  - `com.sawt.common.security`: Spring Security configuration, JWT issuance/validation, Argon2id password encoding, Bucket4j rate limiting, request ID filter, token hashing.
  - `com.sawt.common.exception`: Global exception handler (`@ControllerAdvice`), `ApiException`, standardized `ErrorResponse` envelope.
  - `com.sawt.common.config`: Cross-cutting Spring configs (JPA Auditing, Scheduling, `DevDatabaseSeeder`).
  - `com.sawt.common.audit`: Centralized audit logging infrastructure with secret redaction and 90-day retention cleanup.
  - `com.sawt.common.notification`: Transactional outbox (`OutboxEntry`, `OutboxRelay`, `OutboxCleanupJob`) and RabbitMQ event publisher (`RabbitNotificationPublisher`, `RabbitTopologyConfig`).
  - `com.sawt.common.mail`: Generic SMTP sender, localized (`en`/`ar`) Thymeleaf email templates, and RabbitMQ email consumer (`EmailNotificationConsumer`).
- **Database & Conventions**:
  - **Flyway Migrations**: Schema changes must be added as versioned Flyway migrations under `apps/api/src/main/resources/db/migration/` (`V<n>__<description>.sql`), which is the source of truth for the database schema.
  - **Logging & Boilerplate**: Prefer Lombok annotations (such as `@Slf4j` instead of manual `LoggerFactory`) where appropriate.
  - **OpenAPI**: Document new/updated endpoints in `contracts/openapi.yml` (served via Springdoc OpenAPI / Swagger UI).
- **Inter-Slice Communication**:
  - High cohesion within each slice, loose coupling between slices.
  - A slice must never reach into another slice's private JPA repositories or internal database entities.
  - Inter-slice coordination must use explicit public service methods, internal Spring application events, or shared IDs.
- **Testing**: Test at the slice level (e.g. slice integration tests using `@WebMvcTest`, `@DataJpaTest`, or full `@SpringBootTest` / Testcontainers focused on the feature slice).

---

## 6. Common Commands (`Taskfile.yml`)

Use [Taskfile.yml](./Taskfile.yml) at the repository root for standard workflows:

- `task infra`: Start local Postgres, Redis, Mailpit, and RabbitMQ containers.
- `task dev`: Start infra and run the Spring Boot API locally.
- `task seed`: Seed the local development database.
- `task test` / `task api:test`: Run test suites.
- `task lint` / `task api:lint`: Run checks (`check -x test`).
- `task ci`: Run lint, test, and build sequentially.
