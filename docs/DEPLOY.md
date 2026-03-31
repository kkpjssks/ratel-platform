# ratel-platform — Deployment Guide

Audience: platform/SRE engineers deploying and operating this service.
This document covers the full path from local development through staging to production.

---

## Architecture Decision

**Chosen architecture: Kubernetes (production) + Docker Compose (local)**

| Decision | Choice | Rationale |
|---|---|---|
| Container runtime | Docker / OCI | Standard, CI-portable |
| Orchestration | Kubernetes | Internal production standard |
| Redis production target | Managed Redis, single primary endpoint | See Redis section below |
| Config model | ConfigMap (non-sensitive) + K8s Secret (sensitive) | No secrets in image or env var names |
| Ingress | Nginx Ingress + cert-manager TLS | Zero extra complexity, widely supported |
| Rollout model | RollingUpdate maxUnavailable=0 maxSurge=1 | Zero-downtime; safe with PDB |
| Scaling | HPA CPU 70%, min 2, max 5 | I/O-bound workload, CPU is a reliable proxy |
| Health probes | startup + liveness (/liveness) + readiness (/readiness) | Redis failure gates readiness by default |

### Redis production choice

The app uses a **single multiplexed Lettuce connection** (`StatefulRedisConnection`).
It does **not** support Redis Cluster (no hash-slot routing in the Lua evaluation path).
It **does** support Sentinel via `redis-sentinel://` URI.

**Production recommendation:**
- Use **managed Redis** (AWS ElastiCache, GCP Memorystore, Azure Cache) with cluster mode **OFF**.
  The cloud provider handles replication and transparent failover; the single-endpoint model matches the connection design.
- URI scheme: `rediss://` (TLS mandatory in production).
- Sentinel is an acceptable self-hosted alternative: use `redis-sentinel://sentinels,host:port/mymaster`.
- Redis Cluster is **not supported** — do not enable cluster mode.

---

## Repository layout (deployment assets)

```
deploy/
└── k8s/
    ├── base/                       Kustomize base (all environments share this)
    │   ├── kustomization.yaml
    │   ├── namespace.yaml          namespace: ratel-prod (overlays override name)
    │   ├── configmap.yaml          non-sensitive runtime config
    │   ├── secret.example.yaml     template — copy and fill before applying
    │   ├── external-secret.yaml    ESO template for Vault / AWS SM / GCP SM
    │   ├── deployment.yaml         3-replica production Deployment
    │   ├── service.yaml            ClusterIP Service
    │   ├── ingress.yaml            Nginx Ingress with TLS
    │   ├── hpa.yaml                HPA: CPU 70%, 2–5 replicas
    │   ├── pdb.yaml                PodDisruptionBudget: minAvailable=2
    │   ├── network-policy.yaml     default-deny + targeted allow rules
    │   └── service-monitor.yaml    Prometheus Operator scrape config
    └── overlays/
        ├── staging/                Staging: namespace ratel-staging, 2 replicas, high-cardinality metrics
        │   └── kustomization.yaml
        └── production/             Production: no overrides from base
            └── kustomization.yaml
.github/
└── workflows/
    └── ci.yml                  CI/CD: test → image build → staging deploy → prod deploy
Dockerfile                      multi-stage production image
.dockerignore
docker-compose.yml              local dev (Redis only + optional app profile)
scripts/
└── smoke-test.sh               repeatable post-deploy verification script
docs/DEPLOY.md                  this file
docs/OPERATIONS.md              metrics, alerts, runbook
```

---

## A. Local development

### 1. Redis only (standard dev loop)

```bash
docker compose up redis -d
mvn spring-boot:run -Dspring-boot.run.profiles=dev
```

The `dev` profile provides pre-seeded API keys and points at `redis://localhost:6379`.
Admin key: `dev-admin-key` | Check keys: `dev-check-key-1`, `dev-check-key-2`.

### 2. Full local stack (test the production image)

Build the image first:

```bash
docker build -t ratel-platform:local .
```

Then bring up the full stack:

```bash
docker compose --profile app up
```

The `app` service uses `SPRING_PROFILES_ACTIVE=dev` with `redis://redis:6379` (internal DNS).

### 3. Smoke test local

Use the smoke-test script (runs against localhost:8081 by default):

```bash
./scripts/smoke-test.sh
```

Or test manually:

```bash
# Liveness
curl -s http://localhost:8081/actuator/health/liveness | jq .

# Rate limit check
curl -s -X POST http://localhost:8081/v1/check \
  -H "X-Api-Key: dev-check-key-1" \
  -H "Content-Type: application/json" \
  -d '{"tenantId":"tenant-acme","key":"user:123","ruleId":"api-default"}' | jq .

# Admin: list rules
curl -s http://localhost:8081/v1/admin/rules/tenant-acme \
  -H "X-Api-Key: dev-admin-key" | jq .
```

---

## B. Build and image publish

### Build the JAR (CI or local)

```bash
mvn clean verify
```

### Build and push the Docker image

```bash
# Set these from your CI environment
REGISTRY=your-registry.example.com
IMAGE=$REGISTRY/ratel-platform
TAG=$(git rev-parse --short HEAD)   # use git SHA, not 'latest'

docker build -t $IMAGE:$TAG .
docker push $IMAGE:$TAG

# Also tag as 'edge' for staging tracking (optional convention)
docker tag $IMAGE:$TAG $IMAGE:edge
docker push $IMAGE:edge
```

**Never use `latest` as a production image tag.**
The SHA-based tag makes every rollout auditable and rollback deterministic.

### BuildKit cache (CI speedup)

```bash
docker buildx build \
  --cache-from type=registry,ref=$IMAGE:buildcache \
  --cache-to   type=registry,ref=$IMAGE:buildcache,mode=max \
  -t $IMAGE:$TAG --push .
```

---

## C. Environment structure

| Parameter | Local (dev) | Staging | Production |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `dev` | `prod` | `prod` |
| `RATEL_ADMIN_KEY` | `dev-admin-key` | Random strong key | Random strong key (secret manager) |
| `RATEL_REDIS_URI` | `redis://localhost:6379` | `rediss://…staging-redis…` | `rediss://…prod-redis…` |
| `RATEL_FAILURE_POLICY` | `FAIL_OPEN` | `FAIL_OPEN` | `FAIL_OPEN` (operator decision) |
| `RATEL_PROMETHEUS_ACCESS` | `INTERNAL_ONLY` | `INTERNAL_ONLY` | `INTERNAL_ONLY` |
| `RATEL_METRICS_HIGH_CARDINALITY_TAGS` | `true` (optional) | `true` (useful) | `false` |
| `RATEL_LIMITER_MAX_RULES_PER_TENANT` | `1000` | `1000` | `1000` |
| Replicas | 1 (local K8s) | 2 | 3 |

Staging and production differ **only** in image tag, replica count, Redis URI, and API keys.
No code path differences. The `prod` Spring profile is used for both.

---

## D. Secrets handling

### What must be in a secret manager (never in source control)

| Secret | Where | Rotation frequency |
|---|---|---|
| `RATEL_ADMIN_KEY` | K8s Secret / Vault | Quarterly or on suspected compromise |
| `RATEL_REDIS_URI` | K8s Secret / Vault | On endpoint migration only |
| Check keys (`application-keys.yaml`) | K8s Secret / Vault | Per-client lifecycle |

### Applying secrets manually (small teams)

```bash
# Copy and edit the example
cp deploy/k8s/secret.example.yaml /tmp/ratel-secret.yaml
# Fill in RATEL_ADMIN_KEY, RATEL_REDIS_URI, and check-keys block

kubectl apply -f /tmp/ratel-secret.yaml -n ratel-prod
rm /tmp/ratel-secret.yaml  # do not leave on disk
```

### Applying secrets via External Secrets Operator (recommended)

Pre-load your secrets into Vault / AWS Secrets Manager:

```
ratel/prod/admin-key        → plain string
ratel/prod/redis-uri        → rediss://:password@host:6380
ratel/prod/check-keys-yaml  → YAML block (see secret.example.yaml format)
```

Then apply the ESO template:

```bash
kubectl apply -f deploy/k8s/external-secret.yaml -n ratel-prod
# ESO creates/updates the 'ratel-secret' K8s Secret automatically
```

### Secret reload

This service **requires a pod restart to pick up new secrets** (Spring Boot reads env vars at startup).
After updating the K8s Secret, trigger a rollout:

```bash
kubectl rollout restart deployment/ratel-platform -n ratel-prod
```

ESO with `refreshInterval: 1h` will update the Secret contents automatically,
but the Deployment does not auto-roll. Use a stakater/Reloader sidecar if you want
automatic rolling restarts on Secret changes.

---

## E. First-time cluster setup (production)

### Prerequisites

- `kubectl` with cluster access and `ratel-prod` namespace create permissions
- `kustomize` CLI installed
- Nginx Ingress controller installed
- cert-manager installed with a working `ClusterIssuer`
- Prometheus Operator (optional, for ServiceMonitor)
- External Secrets Operator (optional, for Vault/SM integration)

### Step-by-step initial deploy

```bash
# 1. Apply Secret (must exist before the Deployment starts)
#    Option A — manual:
cp deploy/k8s/base/secret.example.yaml /tmp/ratel-secret.yaml
# Edit /tmp/ratel-secret.yaml — fill in RATEL_ADMIN_KEY, RATEL_REDIS_URI, and check-keys
kubectl apply -f /tmp/ratel-secret.yaml -n ratel-prod
rm /tmp/ratel-secret.yaml
#    Option B — ESO (recommended):
kubectl apply -f deploy/k8s/base/external-secret.yaml -n ratel-prod

# 2. Set the image tag in the production overlay (replace abc1234 with real git SHA)
cd deploy/k8s/overlays/production
kustomize edit set image your-registry/ratel-platform=your-registry/ratel-platform:abc1234
cd -

# 3. Apply all production resources via Kustomize (creates namespace, configmap,
#    deployment, service, ingress, hpa, pdb, network-policy, service-monitor)
kustomize build deploy/k8s/overlays/production | kubectl apply -f -

# 4. Watch the rollout
kubectl rollout status deployment/ratel-platform -n ratel-prod --timeout=10m

# 5. Run smoke tests
./scripts/smoke-test.sh https://ratel.internal.example.com MY_ADMIN_KEY MY_CHECK_KEY tenant-a
```

---

## F. Routine deployments (rolling update)

CI/CD handles this automatically for main-branch pushes (see `.github/workflows/ci.yml`).
For manual/emergency deployments:

```bash
# Build and push new image
TAG=$(git rev-parse --short HEAD)
REGISTRY=your-registry.example.com
IMAGE=$REGISTRY/ratel-platform

docker build -t $IMAGE:$TAG . && docker push $IMAGE:$TAG

# Update the overlay and apply
cd deploy/k8s/overlays/production
kustomize edit set image your-registry/ratel-platform=$IMAGE:$TAG
cd -
kustomize build deploy/k8s/overlays/production | kubectl apply -f -

# Watch the rollout
kubectl rollout status deployment/ratel-platform -n ratel-prod --timeout=10m

# Smoke test
./scripts/smoke-test.sh https://ratel.internal.example.com $ADMIN_KEY $CHECK_KEY tenant-a
```

The rolling update strategy (`maxUnavailable=0`, `maxSurge=1`) ensures:
- A new pod must pass the startup probe before any old pod is terminated.
- The PDB guarantees at least 2 pods serve traffic throughout.
- The `preStop` sleep of 5 s lets kube-proxy drain connections before SIGTERM.

---

## G. Staging deployment

The staging overlay (`deploy/k8s/overlays/staging`) automatically applies:
- Namespace: `ratel-staging`
- Replicas: 2
- HPA: min 1, max 3
- PDB: minAvailable=1 (allows node drain with 2 replicas)
- Ingress host: `ratel-staging.internal.example.com`
- `RATEL_METRICS_HIGH_CARDINALITY_TAGS=true` for per-tenant debugging
- Relaxed topology spread (single-zone staging clusters)

```bash
# Apply staging secrets first (separate from production secrets)
cp deploy/k8s/base/secret.example.yaml /tmp/ratel-staging-secret.yaml
# Edit with staging values, change namespace to ratel-staging
kubectl apply -f /tmp/ratel-staging-secret.yaml -n ratel-staging
rm /tmp/ratel-staging-secret.yaml

# Set the image tag
cd deploy/k8s/overlays/staging
kustomize edit set image your-registry/ratel-platform=your-registry/ratel-platform:$TAG
cd -

# Apply
kustomize build deploy/k8s/overlays/staging | kubectl apply -f -
kubectl rollout status deployment/ratel-platform -n ratel-staging --timeout=5m

# Smoke test against staging
./scripts/smoke-test.sh https://ratel-staging.internal.example.com $STAGING_ADMIN_KEY $STAGING_CHECK_KEY tenant-a
```

---

## H. Health and readiness probe semantics

| Probe | Endpoint | What it checks | Failure action |
|---|---|---|---|
| Startup | `/actuator/health/liveness` | JVM alive | Pod restarted after 70 s |
| Liveness | `/actuator/health/liveness` | JVM alive (not deadlocked) | Pod restarted |
| Readiness | `/actuator/health/readiness` | JVM + Redis connectivity | Pod removed from Service endpoints |

**Redis outage behaviour:**

- Readiness fails → pod removed from rotation → load balancer stops routing here.
- With `FAIL_OPEN`, the app would still serve traffic (allowing requests unmetered).
  If you prefer pods to stay in rotation during Redis outages, add to ConfigMap:
  ```
  MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_EXCLUDE: "redis"
  ```
- With `FAIL_CLOSED`, removing pods from rotation during Redis outages is correct.

The circuit breaker (5 consecutive failures → 10 s open) handles Redis instability
at the application layer independently of the readiness probe.

---

## I. Post-deploy smoke tests

Run these immediately after every production deployment:

```bash
HOST=https://ratel.internal.example.com
ADMIN_KEY=<your-admin-key>
CHECK_KEY=<a-check-key>

# 1. Liveness
curl -sf $HOST/actuator/health/liveness | jq .status
# Expected: "UP"

# 2. Readiness (includes Redis)
curl -sf $HOST/actuator/health/readiness | jq .status
# Expected: "UP"

# 3. Check endpoint (rate limit allowed)
curl -sf -X POST $HOST/v1/check \
  -H "X-Api-Key: $CHECK_KEY" \
  -H "Content-Type: application/json" \
  -d '{"tenantId":"tenant-a","key":"smoke-test","ruleId":"api-default"}' | jq .allowed
# Expected: true (or false if quota exhausted — check X-RateLimit-Remaining)

# 4. Admin endpoint (auth required)
curl -sf $HOST/v1/admin/rules/tenant-a \
  -H "X-Api-Key: $ADMIN_KEY" | jq length
# Expected: integer ≥ 0

# 5. Metrics endpoint accessible from within the cluster
kubectl exec -n ratel-prod deploy/ratel-platform -- \
  wget -qO- http://localhost:8081/actuator/prometheus | grep ratel_check
# Expected: lines starting with ratel_check_requests_total
```

---

## J. Rollback

### Immediate rollback (bad image)

```bash
# Roll back to the previous Deployment revision
kubectl rollout undo deployment/ratel-platform -n ratel-prod

# Confirm rollback completed
kubectl rollout status deployment/ratel-platform -n ratel-prod

# Identify the rolled-back image
kubectl get deployment ratel-platform -n ratel-prod \
  -o jsonpath='{.spec.template.spec.containers[0].image}'
```

### Targeted rollback (specific revision)

```bash
# List revisions
kubectl rollout history deployment/ratel-platform -n ratel-prod

# Roll back to a specific revision
kubectl rollout undo deployment/ratel-platform --to-revision=3 -n ratel-prod
```

### ConfigMap or Secret rollback

K8s does not version ConfigMaps/Secrets automatically.
Best practice: store them in Git and re-apply the previous commit's version.

```bash
git show HEAD~1:deploy/k8s/configmap.yaml | kubectl apply -f - -n ratel-prod
kubectl rollout restart deployment/ratel-platform -n ratel-prod
```

---

## K. Observability

### Key metrics to alert on

| Metric | Alert condition | Severity |
|---|---|---|
| `ratel_redis_circuit_transitions_total{state="open"}` | rate > 0 for 5 min | Critical |
| `ratel_backend_failures_total` | rate > 0 for 5 min | Warning |
| `ratel_check_latency_seconds{quantile="0.99"}` | > 0.5 s | Warning |
| `kube_deployment_status_replicas_available` | < 2 | Critical |
| `container_memory_working_set_bytes` | > 450 Mi (of 512 Mi limit) | Warning |
| `ratel_redis_noscript_recoveries_total` | rate > 0 (informational) | Info |

See `docs/OPERATIONS.md` for full PromQL examples and dashboard panel recommendations.

### Request tracing

Every request carries `X-Request-Id` (set by `RequestContextFilter`).
All log lines include this header as a structured field. To trace a specific request:

```bash
kubectl logs -n ratel-prod -l app.kubernetes.io/name=ratel-platform \
  --since=1h | grep '"requestId":"<the-id>"'
```

Logs are structured JSON (Logstash Logback Encoder). Ship them to your log aggregator
(Loki, Elasticsearch, Splunk) and index on `requestId`, `tenantId`, and `ruleId`.

---

## L. Scaling notes

**Stateless design**: all rate limit state is in Redis. Any replica can serve any request.
Scaling out (more pods) does not require Redis reconfiguration.

**Vertical scaling**: if memory pressure is observed, increase the Deployment memory limit
and verify `MaxRAMPercentage` still leaves enough off-heap for Netty/Lettuce buffers.
Rule of thumb: heap ≤ 75% of limit; remaining 25% for off-heap.

**HPA ceiling**: the max of 5 replicas exists to prevent runaway scaling during Redis outages
(fail-open floods). Adjust if legitimate traffic justifies more.

---

## M. Known limitations

| Limitation | Impact | Mitigation |
|---|---|---|
| Single Redis connection per pod | Not Redis Cluster compatible | Use standalone managed Redis with transparent failover |
| No live config reload | Secret/config changes require a pod restart | Use Reloader operator if live reload is needed |
| Check keys in YAML file | Updating keys requires a Secret update + rollout | Acceptable for internal services; API-driven key management is a future enhancement |
| In-memory algorithm state is pod-local | Each pod maintains its own in-memory counter state; Redis-backed evaluation is the source of truth | Non-issue for Redis-backed use; only affects in-memory backend (dev/test) |
| No mutual TLS between app and Redis | Redis auth via URI password only | Acceptable for managed Redis with VPC/private endpoint isolation; add `rediss://` TLS |

---

## N. Config reference (all env vars)

| Variable | Required | Default | Description |
|---|---|---|---|
| `SPRING_PROFILES_ACTIVE` | Yes | — | Must be `prod` in all non-local environments |
| `RATEL_ADMIN_KEY` | Yes | — | Master API key. No default in prod profile |
| `RATEL_REDIS_URI` | Yes | — | Redis URI. Use `rediss://` for TLS |
| `RATEL_REDIS_CONNECT_TIMEOUT_MS` | No | `2000` | ms to establish a Redis connection |
| `RATEL_REDIS_COMMAND_TIMEOUT_MS` | No | `500` | ms to wait for a Redis reply |
| `RATEL_FAILURE_POLICY` | No | `FAIL_OPEN` | `FAIL_OPEN` or `FAIL_CLOSED` |
| `RATEL_PROMETHEUS_ACCESS` | No | `AUTH_REQUIRED` | `AUTH_REQUIRED`, `INTERNAL_ONLY`, or `DISABLED` |
| `RATEL_METRICS_HIGH_CARDINALITY_TAGS` | No | `false` | Enable per-tenant/rule metric tags (staging only) |
| `RATEL_LIMITER_MAX_RULES_PER_TENANT` | No | `1000` | Hard limit on rules per tenant |
| `SPRING_CONFIG_ADDITIONAL_LOCATION` | No | — | Path to additional config files (e.g. mounted secret YAML) |
| `JAVA_TOOL_OPTIONS` | No | Set in ConfigMap | JVM flags. Override to add GC logging, heap dumps |
