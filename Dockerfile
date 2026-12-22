# Java Spring Multi-stage build
FROM eclipse-temurin:25-jdk AS builder
ARG SERVICE_NAME
WORKDIR /build

# 1. Copy Gradle wrapper and build scripts first to maximize Docker layer caching
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY shared-libs/shared-exception/build.gradle.kts ./shared-libs/shared-exception/build.gradle.kts
COPY shared-libs/shared-security/build.gradle.kts ./shared-libs/shared-security/build.gradle.kts
COPY catalog-service/build.gradle.kts ./catalog-service/build.gradle.kts
COPY user-service/build.gradle.kts ./user-service/build.gradle.kts

RUN chmod +x gradlew

# 2. Pre-fetch dependencies (cached unless build scripts or libs.versions.toml change)
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :${SERVICE_NAME}:dependencies --no-daemon

# 3. Copy source code and build bootable JAR
COPY shared-libs ./shared-libs
COPY ${SERVICE_NAME} ./${SERVICE_NAME}

RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :${SERVICE_NAME}:bootJar --no-daemon

FROM eclipse-temurin:25-jre-alpine
ARG SERVICE_NAME
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app

COPY --from=builder --chown=app:app /build/${SERVICE_NAME}/build/libs/*.jar app.jar

USER app

ENTRYPOINT ["java", "-jar", "app.jar"]
