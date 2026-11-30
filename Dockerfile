# syntax=docker/dockerfile:1.7
#
# Two runtime targets:
#   native (default in compose) - GraalVM native image, ~40-80 MB RSS, starts in milliseconds
#   jvm                         - regular JVM with low-memory flags, ~100-150 MB RSS, faster to build
#
#   docker compose build                        # native
#   DISCOUNTEER_TARGET=jvm docker compose build # jvm

# ---------- web UI ----------
FROM node:22-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

# ---------- shared Gradle setup ----------
FROM eclipse-temurin:21-jdk AS jvm-build
WORKDIR /app
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon -q help
COPY src src
COPY --from=web /web/build web/build
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon installDist -x test

FROM ghcr.io/graalvm/native-image-community:25 AS native-build
# gradlew needs xargs
RUN microdnf install -y findutils && microdnf clean all
WORKDIR /app
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon -q help
COPY src src
COPY --from=web /web/build web/build
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon nativeCompile -x test

# ---------- runtime: JVM ----------
FROM eclipse-temurin:21-jre-alpine AS jvm
RUN adduser -D -u 10001 discounteer
COPY --from=jvm-build /app/build/install/discounteer /app
USER discounteer
ENV JAVA_OPTS="-XX:+UseSerialGC -Xmx96m -Xss512k -XX:MaxMetaspaceSize=80m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=32m -XX:+ExitOnOutOfMemoryError -Xshare:auto"
EXPOSE 8080
ENTRYPOINT ["/app/bin/discounteer"]

# ---------- runtime: native ----------
# The binary links dynamically against glibc and zlib. Debian slim ships both (glibc 2.36, newer than the
# Oracle Linux 9 builder's 2.34), on amd64 and arm64.
FROM debian:bookworm-slim AS native
RUN useradd --system --uid 10001 discounteer
COPY --from=native-build /app/build/native/nativeCompile/discounteer /app/discounteer
USER discounteer
EXPOSE 8080
ENTRYPOINT ["/app/discounteer"]
