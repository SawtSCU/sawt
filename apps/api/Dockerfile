# syntax=docker/dockerfile:1

# ---- build ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

# Copy Gradle wrapper and root configuration
COPY gradlew gradlew.bat ./
COPY gradle gradle
COPY settings.gradle.kts build.gradle.kts gradle.properties ./

# Copy API module only
COPY apps/api apps/api

# Build API JAR using root Gradle wrapper
RUN ./gradlew :apps:api:bootJar -x test --no-daemon

# ---- runtime ----
FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 sawt
WORKDIR /app
COPY --from=build /workspace/apps/api/build/libs/*.jar app.jar
USER sawt
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
