# syntax=docker/dockerfile:1

# ---- build ----
FROM gradle:8.14-jdk21 AS build
USER root
WORKDIR /workspace
COPY settings.gradle.kts build.gradle.kts ./
COPY src src
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon bootJar -x test

# ---- runtime ----
FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 sawt
WORKDIR /app
COPY --from=build /workspace/build/libs/*.jar app.jar
USER sawt
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]