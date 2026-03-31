# Ratel — Distributed Rate Limiting Platform

A production-grade, multi-tenant rate limiting service built on **Spring Boot 3.3** and **Redis**.
Exposes a simple HTTP API that callers use to check and enforce rate limits across distributed
services — no SDK integration required.

## Features

- **Four algorithms** — Token Bucket, Fixed Window, Sliding Window, Leaky Bucket
- **Multi-tenant** — API keys are scoped to individual tenants; admin keys span all tenants
- **Redis-backed** — atomic Lua scripts; no read-modify-write races across nodes
- **EVALSHA + NOSCRIPT retry** — transparent recovery when Redis flushes its script cache
- **Failure policies** — `FAIL_OPEN` (allow on Redis error) or `FAIL_CLOSED` (deny on Redis error)
- **Dry-run mode** — evaluate a rule without consuming capacity (pre-flight checks)
- **Weighted tokens** — a single call can consume N tokens (bulk API cost accounting)
- **Rule seeding** — pre-populate rules from YAML at startup; existing rules are never overwritten
- **Admin audit logging** — structured INFO logs for every rule mutation (actor, tenant, ruleId, outcome, requestId)
- **Structured logging** — JSON via Logstash encoder; `requestId`, `tenant`, `rule` in every log line
- **Prometheus metrics** — cardinality-safe by default (`tenant`/`rule` tags opt-in)
- **Request hardening** — 16 KB body cap (413); Jackson parser limits on field length and nesting depth

---

## Quick Start

### Prerequisites

- Java 21+
- Maven 3.9+
- Docker (for Redis)

### 1. Start Redis

The project ships a Docker Compose file that runs a **project-owned Redis on host port 6380**,
avoiding conflicts with any Redis already running on the system default port 6379.

```bash
# Recommended: project-isolated Redis container
docker compose up redis -d
```

This binds `localhost:6380` on your machine only. Your existing Redis on 6379 is unaffected.

### 2. Run the application

**PowerShell:**
```powershell
mvn spring-boot:run "-Dspring-boot.run.profiles=dev"
```

**bash / zsh:**
```bash
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

The service starts on `http://localhost:8081`.

The `dev` profile defaults to `redis://localhost:6380` (the Docker container above).

#### Alternative: use an existing authenticated Redis

If you want to point at your existing Redis on 6379 instead:

**PowerShell:**
```powershell
$env:RATEL_REDIS_URI = "redis://:yourpassword@localhost:6379"
mvn spring-boot:run "-Dspring-boot.run.profiles=dev"
```

**bash / zsh:**
```bash
RATEL_REDIS_URI=redis://:yourpassword@localhost:6379 \
  mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

Replace `yourpassword` with the actual password. Omit `/:password` if no auth is required.

**Dev profile keys:**
| Key | Role | Tenant |
|-----|------|--------|
| `dev-admin-key` | Admin (all tenants) | — |
| `dev-check-key-1` | Check only | `tenant-acme` |
| `dev-check-key-2` | Check only | `tenant-beta` |

### 3. Create a rule

```bash
curl -s -X POST http://localhost:8081/v1/admin/rules/tenant-acme \
  -H "X-Api-Key: dev-admin-key" \
  -H "Content-Type: application/json" \
  -d '{"ruleId":"api-default","algorithm":"TOKEN_BUCKET","limitRequests":10,"windowSeconds":60}' \
  | jq .
```

### 4. Check the rate limit

```bash
curl -s -X POST http://localhost:8081/v1/check \
  -H "X-Api-Key: dev-check-key-1" \
  -H "Content-Type: application/json" \
  -d '{"tenantId":"tenant-acme","key":"user:42","ruleId":"api-default"}' \
  | jq .
```

---

## Build

```bash
mvn clean verify          # compile, test, package
mvn test                  # tests only (Redis IT tests need Redis on localhost:6380)
mvn -DskipTests package   # package without tests
```

The artifact is `target/ratel-platform-1.0.0-SNAPSHOT.jar`.

---

## Configuration

All configuration lives under the `ratel.*` namespace in `application.yml`.
Production secrets are supplied via environment variables — no secrets in source.

### Key environment variables

| Variable | Required in prod | Default | Description |
|----------|-----------------|---------|-------------|
| `RATEL_ADMIN_KEY` | **yes** | `change-me-in-prod` | Master admin API key |
| `RATEL_REDIS_URI` | **yes** | `redis://localhost:6380` (dev) | Lettuce URI (`redis://` or `rediss://`) |
| `SPRING_PROFILES_ACTIVE` | yes | — | Set to `prod` in production |
| `RATEL_REDIS_CONNECT_TIMEOUT_MS` | no | `2000` | Redis connect timeout (ms) |
| `RATEL_REDIS_COMMAND_TIMEOUT_MS` | no | `500` | Redis command timeout (ms) |
| `RATEL_FAILURE_POLICY` | no | `FAIL_OPEN` | `FAIL_OPEN` or `FAIL_CLOSED` |
| `RATEL_PROMETHEUS_ACCESS` | no | `AUTH_REQUIRED` | `AUTH_REQUIRED` \| `INTERNAL_ONLY` \| `DISABLED` |
| `RATEL_METRICS_HIGH_CARDINALITY_TAGS` | no | `false` | Add `tenant`/`rule` tags to metrics |

### Profiles

| Profile | Purpose |
|---------|---------|
| *(none)* | Base defaults, warn-level admin key |
| `dev` | Pre-populated keys, DEBUG logging, Redis at `localhost:6380` (project Docker Redis) |
| `prod` | All secrets required via env-vars, WARN logging |
| `test` | In-memory backend — no Redis needed (used by unit tests) |
| `redis-it` | Real Redis integration tests (requires Redis on `localhost:6380`) |

### Rule seeding

Pre-populate rules from YAML — existing rules are never overwritten on restart:

```yaml
ratel:
  seed-rules:
    - rule-id: api-default
      tenant-id: acme
      algorithm: TOKEN_BUCKET
      limit-requests: 100
      window-seconds: 60
      failure-policy: FAIL_OPEN
```

---

## API

Full reference: [docs/API.md](docs/API.md)

### POST /v1/check

Evaluate a rate-limit rule for a key.

```bash
curl -X POST http://localhost:8081/v1/check \
  -H "X-Api-Key: <check-key>" \
  -H "Content-Type: application/json" \
  -d '{"tenantId":"acme","key":"user:42","ruleId":"api-default"}'
```

**200 — allowed:**
```json
{"allowed":true,"algorithm":"token_bucket","remaining":9,"retryAfterMs":0,"ruleId":"api-default","backend":"redis","requestId":"..."}
```

**429 — rate limited** (with `Retry-After`, `X-RateLimit-*` headers):
```json
{"allowed":false,"algorithm":"token_bucket","remaining":0,"retryAfterMs":45000,"ruleId":"api-default","backend":"redis","requestId":"..."}
```

### Admin endpoints (require admin key)

```
GET    /v1/admin/rules/{tenantId}              — list rules
GET    /v1/admin/rules/{tenantId}/{ruleId}     — get single rule
POST   /v1/admin/rules/{tenantId}              — create rule (409 if exists)
PUT    /v1/admin/rules/{tenantId}/{ruleId}     — upsert rule (201 created / 200 updated)
DELETE /v1/admin/rules/{tenantId}/{ruleId}     — delete rule (404 if absent)
```

### Observability

```
GET /actuator/health       — liveness / readiness (public)
GET /actuator/prometheus   — Prometheus scrape (access controlled)
```

---

## Performance Characteristics

**Hot path per check request:**
1. One `System.currentTimeMillis()` call
2. One EVALSHA (40-byte SHA1 digest over the wire, not the full Lua script)
3. One async `.get(commandTimeoutMs)` — blocks the calling virtual thread
4. One Micrometer counter + timer update (O(1) registry lookup)

**Cold-start mitigation:** `AlgorithmWarmupRunner` runs at startup (before the readiness probe turns green) and exercises 200 iterations × 4 algorithms to trigger JIT C1 compilation. First real requests hit compiled code, not the interpreter.

**Concurrency:** Loom virtual threads (`spring.threads.virtual.enabled=true`) allow high request concurrency with a small carrier-thread pool. The Lettuce connection multiplexes all in-flight commands over a single Netty channel — no thread-per-connection overhead.

**EVALSHA vs EVAL:** After startup, all Lua invocations use EVALSHA (40 bytes sent). If Redis flushes its script cache (restart or `SCRIPT FLUSH`), the backend transparently retries with EVAL and reloads the SHA asynchronously — see [`RedisLimiterBackend`](src/main/java/dev/ratel/backend/redis/RedisLimiterBackend.java).

**Baseline validation steps:**
```bash
# Run 10 000 sequential check requests (requires Redis + running service)
ab -n 10000 -c 50 -p check.json -T application/json \
   -H "X-Api-Key: <key>" http://localhost:8081/v1/check
# Expected: p99 < 10 ms on localhost (dominated by Redis round-trip)
```

---

## Algorithms

| Algorithm | Behaviour | Best for |
|-----------|-----------|---------|
| `TOKEN_BUCKET` | Refills continuously; allows bursts up to capacity | General-purpose APIs |
| `FIXED_WINDOW` | Resets at discrete boundaries; simplest | Low-traffic or coarse limits |
| `SLIDING_WINDOW` | Weighted blend of current + previous window | Smooth limits without boundary bursts |
| `LEAKY_BUCKET` | Strict constant output rate; rejects bursts | Upstream protection, strict SLAs |

---

## Project Structure

```
src/
  main/
    java/dev/ratel/
      RatelPlatformApplication.java     ← Spring Boot entry point
      api/
        dto/                            ← CheckRequest, CreateRuleRequest, UpsertRuleRequest
        error/                          ← ApiError, GlobalExceptionHandler
        v1/
          CheckController.java          ← POST /v1/check
          admin/RuleAdminController.java ← admin CRUD
      backend/
        InMemoryLimiterBackend.java     ← test profile (in-memory)
        InMemoryRuleRepository.java
        redis/
          RedisLimiterBackend.java      ← production (Lua + EVALSHA)
          RedisRuleRepository.java
          RedisKeyBuilder.java
          LuaScripts.java
      config/
        RedisConfig.java
        BackendConfig.java
        SeedRulesRunner.java
        ObservabilityConfig.java
        properties/RatelProperties.java ← @ConfigurationProperties(prefix="ratel")
      domain/
        LimitingRule.java, RateDecision.java, AlgorithmType.java, FailurePolicy.java
      observability/
        RatelMetrics.java               ← Micrometer counters + timers
        RequestContextFilter.java       ← X-Request-Id propagation + MDC
      security/
        SecurityConfig.java
        ApiKeyAuthenticationFilter.java ← SHA-256 key hashing, constant-time compare
    resources/
      application.yml                   ← base config
      application-dev.yml
      application-prod.yml
      lua/                              ← Lua scripts (token_bucket, fixed_window, ...)
      logback-spring.xml
  test/
    java/dev/ratel/
      integration/RatelIntegrationTest.java   ← end-to-end (Redis + Spring Boot)
      backend/redis/RedisLimiterBackendIT.java ← Lua script tests (Redis)
      backend/redis/RedisRuleRepositoryIT.java
      algorithm/                              ← unit tests per algorithm
      security/, api/, observability/, ...
    resources/
      application.yml                   ← test profile (in-memory backend)
      application-redis-it.yml          ← redis-it profile
docs/
  API.md            ← full endpoint reference
  OPERATIONS.md     ← env-vars, health checks, metrics
  SECURITY.md       ← key management, threat model
  FAILURE_MODES.md  ← failure policy guide
```

---

## Running Tests

```bash
# All tests (Redis IT tests need: docker compose up redis -d  →  localhost:6380)
mvn test

# Unit tests only (no Redis required)
mvn test -Dtest="!RedisLimiterBackendIT,!RedisRuleRepositoryIT,!RatelIntegrationTest"

# Single test class
mvn test -Dtest=TokenBucketRateLimiterTest
```

Redis-backed tests (`@RedisAvailable`) skip automatically when Redis is not reachable —
no CI failure when Redis is unavailable.

---

## Production Deployment

See [docs/OPERATIONS.md](docs/OPERATIONS.md) for the full guide.

```bash
export SPRING_PROFILES_ACTIVE=prod
export RATEL_ADMIN_KEY=<strong-secret>
export RATEL_REDIS_URI=redis://<host>:6379

java -jar ratel-platform-1.0.0-SNAPSHOT.jar
```

Kubernetes readiness/liveness probes:
```
livenessProbe:  GET /actuator/health/liveness
readinessProbe: GET /actuator/health/readiness
```
