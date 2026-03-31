# Operations Guide

## Environment Variables

| Variable | Required | Default | Description |
|----------|----------|---------|-------------|
| `RATEL_ADMIN_KEY` | yes (prod) | `change-me-in-prod` | Master admin API key |
| `RATEL_REDIS_URI` | yes (prod) | `redis://localhost:6379` | Redis connection URI |
| `RATEL_REDIS_CONNECT_TIMEOUT_MS` | no | `2000` | Redis connect timeout |
| `RATEL_REDIS_COMMAND_TIMEOUT_MS` | no | `500` | Redis command timeout (also used for health check PING) |
| `RATEL_FAILURE_POLICY` | no | `FAIL_OPEN` | `FAIL_OPEN` or `FAIL_CLOSED` |
| `RATEL_LIMITER_MAX_RULES_PER_TENANT` | no | `1000` | Maximum rules a single tenant may create (range: 1–100,000) |
| `RATEL_PROMETHEUS_ACCESS` | no | `AUTH_REQUIRED` | `AUTH_REQUIRED`, `INTERNAL_ONLY`, `DISABLED` |
| `RATEL_METRICS_HIGH_CARDINALITY_TAGS` | no | `false` | Add `tenant`/`rule` tags to metrics (dev/low-tenant only) |
| `SPRING_PROFILES_ACTIVE` | no | (none) | Set to `prod` in production |

## Running

### Development

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

Dev profile uses `dev-admin-key` / `dev-check-key-1` / `dev-check-key-2` by default.

### Production

```bash
export SPRING_PROFILES_ACTIVE=prod
export RATEL_ADMIN_KEY=<secret>
export RATEL_REDIS_URI=redis://<host>:6379
java -jar ratel-platform.jar
```

## Health Checks

- **Liveness**: `GET /actuator/health/liveness`
- **Readiness**: `GET /actuator/health/readiness`
- **Full health** (admin only): `GET /actuator/health`

## Metrics

Prometheus endpoint: `GET /actuator/prometheus`

Key metrics:

| Metric | Tags | Description |
|--------|------|-------------|
| `ratel.check.requests` | `allowed`, `algorithm`, `backend` | Total check evaluations |
| `ratel.check.latency` | `algorithm`, `backend` | End-to-end check latency histogram |
| `ratel.backend.failures` | `policy` | Requests served by failure-policy fallback |
| `ratel.redis.noscript.recoveries` | `algorithm` | EVALSHA received NOSCRIPT (script cache flushed); transparent recovery via EVAL |
| `ratel.redis.circuit.transitions` | `state` (`open`\|`closed`) | Circuit-breaker state transitions (see Degraded Mode below) |
| `ratel.admin.rule.mutations` | `action`, `outcome` | Admin rule create/upsert/delete operations |
| `jvm.*` | — | Standard JVM metrics |

`tenant` and `rule` tags are added to `ratel.check.*` only when `ratel.metrics.high-cardinality-tags=true`.
Keep this `false` in production to prevent Prometheus cardinality explosion.

## Redis Health

`GET /actuator/health` includes a `redis` component that issues an async PING bounded by
`RATEL_REDIS_COMMAND_TIMEOUT_MS`. The response includes `latencyMs` for operational diagnosis:

```json
{"status":"UP","components":{"redis":{"status":"UP","details":{"backend":"redis","latencyMs":1}}}}
```

## Graceful Shutdown

The application is configured for graceful shutdown (`server.shutdown: graceful`).
In-flight requests are given 30 seconds to complete before the process exits.

Send `SIGTERM` to initiate shutdown:

```bash
kill -TERM <pid>
```

---

## Suggested Alerts

These are starting points. Tune thresholds to your traffic profile.

### Critical — page immediately

| Alert | Expression (PromQL sketch) | Meaning |
|-------|---------------------------|---------|
| Redis unavailable | `increase(ratel_backend_failures_total[5m]) > 0` | Rate-limit backend is degraded; FAIL_OPEN requests are passing unchecked |
| High error rate | `rate(http_server_requests_seconds_count{status=~"5.."}[5m]) / rate(http_server_requests_seconds_count[5m]) > 0.01` | >1% of requests returning 5xx |
| JVM out of memory | `jvm_memory_used_bytes{area="heap"} / jvm_memory_max_bytes{area="heap"} > 0.9` | Heap at 90% — likely leak or load spike |

### Warning — investigate within 30 minutes

| Alert | Expression (PromQL sketch) | Meaning |
|-------|---------------------------|---------|
| Elevated Redis latency | `histogram_quantile(0.99, rate(ratel_check_latency_seconds_bucket[5m])) > 0.1` | p99 check latency > 100 ms — Redis is slow or overloaded |
| Sustained Redis failures | `increase(ratel_backend_failures_total[15m]) > 100` | Backend has been in degraded mode for 15+ minutes |
| Circuit breaker open | `increase(ratel_redis_circuit_transitions_total{state="open"}[5m]) > 0` | Redis circuit opened — consecutive failures exceeded threshold; requests short-circuiting |
| NOSCRIPT recovery rate | `increase(ratel_redis_noscript_recoveries_total[5m]) > 5` | Script cache is being flushed repeatedly — investigate Redis restarts or `SCRIPT FLUSH` |
| Admin error rate | `increase(ratel_admin_rule_mutations_total{outcome="error"}[10m]) > 0` | Admin mutations returning errors (Redis write failures) |

### Informational — visible on dashboard

| Metric | What to watch |
|--------|---------------|
| `ratel_check_requests_total{allowed="false"}` | Deny rate per algorithm — sudden drops may indicate a misconfiguration |
| `ratel_admin_rule_mutations_total{outcome="conflict"}` | Repeated 409s suggest a client is not checking for existence before creating |
| `ratel_check_latency_seconds` p50/p99 | Baseline for normal Redis performance |

---

## Degraded Mode Interpretation

When Redis is unreachable, behaviour depends on the configured `failurePolicy` per rule:

| Backend tag in response | Meaning |
|------------------------|---------|
| `redis` | Normal operation |
| `fail-open` | Redis was unavailable; request was **allowed** (capacity not enforced) |
| `fail-closed` | Redis was unavailable; request was **denied** (safety mode) |

The `ratel.backend.failures` counter distinguishes the two failure modes via the `policy` tag.
A non-zero `policy="fail-open"` rate means real traffic is passing **without rate-limit enforcement**.
Alert on this in security-critical deployments.

### What happens to the in-flight rate-limit state during a Redis outage?

State is not lost — Redis retains it. When Redis reconnects, previously accumulated counts resume normally.
There is no in-memory shadow counter. Requests during the outage are simply allowed (FAIL_OPEN) or denied
(FAIL_CLOSED) without updating state.

---

## Recommended Dashboard Panels

1. **Check rate** — `rate(ratel_check_requests_total[1m])` split by `allowed`
2. **Latency p50/p99** — `histogram_quantile(0.5|0.99, rate(ratel_check_latency_seconds_bucket[5m]))`
3. **Backend failures** — `increase(ratel_backend_failures_total[5m])` split by `policy`
4. **Admin mutations** — `increase(ratel_admin_rule_mutations_total[5m])` split by `action`, `outcome`
5. **Circuit breaker** — `increase(ratel_redis_circuit_transitions_total[5m])` split by `state`
6. **JVM heap** — `jvm_memory_used_bytes{area="heap"}` vs `jvm_memory_max_bytes{area="heap"}`
7. **Redis PING latency** — from `/actuator/health` `redis.latencyMs` (scraped via health endpoint metrics)

---

## Supportable Topology Notes

- **Single Redis node**: fully supported. All algorithms work correctly.
- **Redis Sentinel**: supported via Lettuce — use `redis-sentinel://sentinel1:26379,...?masterId=mymaster` as `RATEL_REDIS_URI`.
- **Redis Cluster**: see [Redis Cluster support](../docs/REDIS_TOPOLOGY.md) for hash tag requirements and limitations.
- **TLS / Redis AUTH**: supported via Lettuce URI — use `rediss://user:password@host:6380`.
- **Multiple replicas of this service**: safe. State is fully in Redis; service instances are stateless.
- **Key rotation (API keys)**: restart required. Keys are hashed at startup and not hot-reloaded.
