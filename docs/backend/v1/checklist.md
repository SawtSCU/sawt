# Backend V1 Checklist

- [ ] **Settle the Phase 1 contract and open decisions**
  - [ ] Define request and response JSON.
  - [ ] Use `POST /api/v1/auth/signup` consistently in the API contract and project docs.
  - [ ] Define validation rules and the error format.
  - [ ] Define token lifetimes.
  - [ ] Configure email verification and password-reset tokens to expire after 10 minutes, with the duration set through an environment variable.
  - [ ] Require email verification before password-signup users can log in or receive login tokens.
  - [ ] Define the onboarding state machine and enforce this order: Connection → Calibration → Emergency Setup → Phone Compatibility.
  - [ ] Use Argon2id for password hashing; keep bcrypt only as a fallback.
  - [ ] Send verification and password-reset links by email; decide the production email provider.
  - [ ] Verify Google ID tokens and automatically create a Sawt account for first-time Google sign-in.
  - [ ] Store onboarding language preferences separately for Arabic audio, sign-language dialect, and interface language.

- [ ] **Design and migrate the seven Phase 1 tables**
  - [ ] Define `users`, `user_profiles`, `devices`, `refresh_tokens`, `one_time_tokens`, `setup_progress`, and `audit_log`.
  - [ ] Add IDs, timestamps, uniqueness constraints, indexes, token expiry and revocation fields, and foreign keys.
  - [ ] Use migrations as the schema source of truth.

- [x] **Document the API contract**
  - [x] Add the Phase 1 routes and schemas to OpenAPI.
  - [x] Add request examples and error responses.
  - [x] Treat the contract as the mobile team’s integration target.

- [ ] **Scaffold `apps/api`**
  - [ ] Create a Spring Boot Java service with Spring Web, Spring Security, OAuth2 resource server/JWT support, validation, Spring Data JPA, PostgreSQL, and database migrations.
  - [ ] Add local configuration and environment-variable-based secrets.
  - [ ] Do not commit signing keys or passwords.
  - [ ] Keep the existing Taskfile’s build, test, lint, and run commands working.

- [ ] **Set up local infrastructure**
  - [ ] Add PostgreSQL to the development Docker Compose setup.
  - [ ] Configure the API to connect to PostgreSQL.
  - [ ] Add a health endpoint and migration-on-startup behavior.
  - [ ] Use local HTTP for development.
  - [ ] Require HTTPS/TLS 1.3 at the deployment proxy for production.

- [ ] **Build the core domain and security layer**
  - [ ] Implement repositories and services.
  - [ ] Implement Argon2id password hashing.
  - [ ] Implement short-lived signed access JWTs.
  - [ ] Implement rotating opaque refresh tokens stored safely, such as hashed.
  - [ ] Configure authentication and rate limiting.
  - [ ] Keep refresh-token rotation and revocation atomic.

- [ ] **Implement account endpoints**
  - [ ] Add signup, login, Google sign-in, refresh, logout, email verification, forgot-password, and reset-password endpoints.
  - [ ] Provide a development mail-capture option for email-dependent flows.
  - [ ] Define production email delivery.
  - [ ] Ensure forgot-password responses do not reveal whether an account exists.

- [ ] **Implement onboarding endpoints**
  - [ ] Add `PATCH /api/v1/users/me/onboarding-profile`.
  - [ ] Add `PATCH /api/v1/users/me/setup-status`.
  - [ ] Require authentication.
  - [ ] Derive the user from the JWT.
  - [ ] Validate profile data.
  - [ ] Reject skipped or out-of-order setup steps.

- [ ] **Verify the Phase 1 exit criteria**
  - [ ] Cover registration and login.
  - [ ] Verify password hashing.
  - [ ] Verify token refresh, rotation, and revocation.
  - [ ] Cover email verification and password recovery.
  - [ ] Cover Google sign-in.
  - [ ] Cover authenticated profile updates.
  - [ ] Cover valid and invalid setup progression.
  - [ ] Verify the end-to-end flow: signup → profile/language → all four setup steps → login on another session → revoke/rotate refresh tokens.

- [ ] **Update project docs and task status**
  - [ ] Mark checklist items complete only when their behavior is implemented and verified.
  - [ ] Record differences between the contract, roadmap, and actual behavior.

## Phase 1 Completion Criteria

Phase 1 is complete when a user can signup, complete the profile and ordered setup, log in, and rotate or revoke refresh tokens—the roadmap’s stated exit criteria.

