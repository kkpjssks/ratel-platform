# syntax=docker/dockerfile:1.7
# ── Stage 1: build ─────────────────────────────────────────────────────────────
FROM maven:3-eclipse-temurin-21-alpine AS build

WORKDIR /workspace

# Cache Maven dependencies separately from source code.
# This layer only rebuilds when pom.xml changes.
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -f pom.xml dependency:go-offline -q

COPY src src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -f pom.xml clean package -DskipTests -q && \
    cp target/ratel-platform-*.jar app.jar && \
    java -Djarmode=layertools -jar app.jar extract --destination extracted

# ── Stage 2: runtime ───────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine AS runtime

# Security: run as a dedicated non-root user.
RUN addgroup -S -g 10001 ratel && adduser -S -u 10001 -G ratel ratel

WORKDIR /app

# Copy Spring Boot layers in dependency-first order for maximum cache reuse.
# Application code (the last layer) changes most often; dependencies rarely change.
COPY --from=build --chown=ratel:ratel /workspace/extracted/dependencies/           ./
COPY --from=build --chown=ratel:ratel /workspace/extracted/spring-boot-loader/     ./
COPY --from=build --chown=ratel:ratel /workspace/extracted/snapshot-dependencies/  ./
COPY --from=build --chown=ratel:ratel /workspace/extracted/application/            ./

USER ratel

EXPOSE 8081

# JVM tuning for containerised workloads.
# - UseContainerSupport: honour cgroup memory/CPU limits (default Java 11+, explicit for clarity)
# - MaxRAMPercentage: cap heap at 75 % of the container memory limit
# - ExitOnOutOfMemoryError: let Kubernetes restart cleanly instead of limping
# - security.egd: faster SecureRandom seeding (avoids /dev/random block)
# JAVA_TOOL_OPTIONS is inherited by child processes and printed to stderr on JVM start.
# Override this in the Kubernetes Deployment env block to add GC logging, heap dumps, etc.
ENV JAVA_TOOL_OPTIONS="\
  -XX:+UseContainerSupport \
  -XX:MaxRAMPercentage=75.0 \
  -XX:+ExitOnOutOfMemoryError \
  -Djava.security.egd=file:/dev/./urandom \
  -Dfile.encoding=UTF-8"

# Container-level health check.
# Kubernetes liveness/readiness probes defined in the Deployment override this,
# but this allows `docker run` health tracking without a K8s cluster.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD wget -qO- http://localhost:8081/actuator/health/liveness || exit 1

# Spring Boot 3.2+ launcher (layer-extracted form).
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]

# OCI image metadata
LABEL org.opencontainers.image.title="ratel-platform" \
      org.opencontainers.image.description="Distributed rate limiting platform" \
      org.opencontainers.image.vendor="ratel" \
      org.opencontainers.image.base.name="eclipse-temurin:21-jre-alpine"
