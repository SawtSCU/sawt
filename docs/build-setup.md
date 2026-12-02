# Sawt – Build Setup & Toolchain Guide

This document describes the unified build setup, Gradle wrapper, toolchains, and CI workflows across the Sawt monorepo.

---

## 1. Toolchain Versions

| Component | Version | Notes |
|---|---|---|
| **Root Gradle Wrapper** | `9.7.0` (bin) | Single wrapper at repo root (`gradlew`, `gradlew.bat`) |
| **Java / Toolchain** | JDK `21` (LTS) | Auto-provisioned via Foojay Convention Plugin (Azul Zulu) |
| **Backend API** | Spring Boot `4.1.2` | Spring Framework 7, Java 21, Flyway 12.4.0, PostgreSQL JDBC 42.7.14 |
| **Android AGP** | `9.3.1` | Native built-in Kotlin support |
| **Kotlin** | `2.4.21` | Compose compiler plugin `2.4.21` |
| **Android SDK** | `compileSdk 37`, `targetSdk 37`, `minSdk 26` | Required by Compose BOM `2026.09.00` |
| **Jetpack Compose BOM** | `2026.09.00` | Compose UI 1.12.1, Material 3 1.4.0 |

---

## 2. Java Auto-Provisioning (Foojay)

The monorepo uses `org.gradle.toolchains.foojay-resolver-convention` in `settings.gradle.kts`.
- When building on a machine without a local JDK 21 installation, Gradle automatically downloads Azul Zulu JDK 21 directly into `~/.gradle/jdks/`.
- Developers only need a compatible host JRE/JDK to bootstrap Gradle; Gradle manages the required compilation JDK automatically.

---

## 3. Cross-Platform Android SDK Resolution

Android SDK detection is fully automated and OS-agnostic:
1. **Environment Variables**: Checks `ANDROID_HOME` or `ANDROID_SDK_ROOT`.
2. **Standard OS Locations**: If no environment variable is set and `local.properties` is absent, `settings.gradle.kts` automatically discovers the standard default SDK path:
   - **Windows**: `%LOCALAPPDATA%\Android\Sdk`
   - **macOS**: `~/Library/Android/sdk`
   - **Linux**: `~/Android/Sdk`
   If found, it auto-generates `local.properties` with the path formatted appropriately.
3. **Android Studio**: Opening the project in Android Studio automatically configures SDK paths.
4. **Git Safety**: `local.properties` is ignored in `.gitignore` and is never committed.

---

## 4. Local Development Commands

The root Gradle wrapper manages all subprojects:

```bash
# Build the entire monorepo (API jar + Android debug APK)
./gradlew build

# Build only the Spring Boot API
./gradlew :apps:api:build -x test

# Run API locally (Spring Boot bootRun)
./gradlew :apps:api:bootRun

# Build only the Android debug APK
./gradlew :apps:android:assembleDebug

# Run all unit tests
./gradlew test
```

### Using Task (Taskfile)

```bash
task build          # Build API + Android debug APK
task test           # Run all unit tests
task lint           # Run linters and checks
task compose        # Start Postgres + Redis + Mailpit + RabbitMQ + API in Docker
task infra          # Start only Postgres + Redis + Mailpit + RabbitMQ
task dev            # Start Postgres + Redis + Mailpit + RabbitMQ and run API locally
task api:docker     # Build API container image (sawt-api:dev)
task android:docker # Build Android APK via Docker (zero host dependencies)
```

---

## 5. Dockerized Builds

For environments without local SDKs installed:
- **API**: `docker build -f apps/api/Dockerfile -t sawt-api:dev .`
- **Android APK**: `docker build -f apps/android/Dockerfile --target apk --output type=local,dest=apps/android/build/docker-apk .`

---

## 6. Continuous Integration (CI)

GitHub Actions workflows are located in `.github/workflows/`:
- **`api-ci.yml`**: Runs on pull requests and pushes to `main` affecting `apps/api/**` or Gradle root files. Executes lint, unit tests, and builds the Boot JAR on JDK 21.
- **`android-ci.yml`**: Runs on pull requests and pushes to `main` affecting `apps/android/**` or Gradle root files. Sets up Android SDK 37, runs lint, unit tests, and assembles `android-debug.apk`.
