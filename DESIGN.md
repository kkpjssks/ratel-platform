# Ratel Platform — Design Document

## Overview

Ratel is a production-grade distributed rate limiting platform built on Spring Boot 3 / Java 21.
It exposes a simple HTTP API that callers use to check whether a request should be allowed
under a pre-configured rule.

## Architecture

```
┌──────────────────────────────────────────────────────────┐
│                     HTTP Layer (Spring MVC)               │
│  POST /v1/check    GET /v1/admin/rules    /actuator/*     │
└───────────────────────────┬──────────────────────────────┘
                            │
┌───────────────────────────▼──────────────────────────────┐
│                  Security Layer                           │
│  ApiKeyAuthenticationFilter → ApiKeyAuthentication        │
│  SecurityConfig (RBAC: ROLE_CHECK, ROLE_ADMIN)            │
└───────────────────────────┬──────────────────────────────┘
                            │
┌───────────────────────────▼──────────────────────────────┐
│                  Domain / Port Layer                      │
│  LimiterBackend (evaluate)   RuleRepository (CRUD)        │
│  LimitingRule   RateDecision  TenantContext               │
└─────────────┬──────────────────────┬─────────────────────┘
              │                      │
┌─────────────▼──────┐   ┌───────────▼────────────────────┐
│  In-Memory Backend │   │  Redis Backend                  │
│  (test profile)    │   │  Lua scripts, atomic ops        │
└────────────────────┘   └────────────────────────────────┘
```

## Domain Model

| Type | Role |
|------|------|
| `LimitingRule` | Immutable config: algorithm, limit, window, failure policy |
| `RateDecision` | Result of one evaluation: allowed/denied, remaining, retryAfter |
| `TenantContext` | Authenticated caller: tenantId, apiKeyId, roles |
| `LimiterBackend` | Port — evaluate a rule for a key |
| `RuleRepository` | Port — CRUD for LimitingRule definitions |
| `AlgorithmType` | Enum: TOKEN_BUCKET, FIXED_WINDOW, SLIDING_WINDOW, LEAKY_BUCKET |
| `FailurePolicy` | Enum: FAIL_OPEN, FAIL_CLOSED |

## Algorithms

All four algorithms live in `dev.ratel.algorithm.*` and were validated with 45+ unit tests
before the production migration began.

| Algorithm | Burst handling | Memory | Notes |
|-----------|---------------|--------|-------|
| Token Bucket | Smoothed refill | O(keys) | Default; fractional refill to avoid integer division loss |
| Fixed Window | Hard reset | O(keys) | Simple; susceptible to boundary bursts |
| Sliding Window | Weighted two-window | O(keys) | Approximation; good accuracy/cost balance |
| Leaky Bucket | Virtual drain | O(keys) | Strict output rate; queue-free model |

## Security Model

Two API key tiers:

- **Check keys** (`ROLE_CHECK`) — may call `POST /v1/check` only. Scoped to a tenant.
- **Admin key** (`ROLE_ADMIN + ROLE_CHECK`) — may call admin endpoints and actuator.

Keys are supplied via the `X-Api-Key` header and resolved from configuration.
All key comparisons use SHA-256 hashing; admin key comparison is constant-time.

## Failure Modes

When the rate-limit backend is unavailable the platform applies the rule's `FailurePolicy`:

- `FAIL_OPEN` — allow the request; emit a metric (`ratel.backend.failure`).
- `FAIL_CLOSED` — deny the request; return 429 with `backend: fail-closed`.

See [docs/FAILURE_MODES.md](docs/FAILURE_MODES.md) for the full decision tree.

## Observability

- **Metrics**: Micrometer → Prometheus (`/actuator/prometheus`)
- **Health**: Spring Boot Actuator (`/actuator/health`) with Redis liveness check (async PING with latency detail)
- **Logging**: SLF4J + Logback; JSON in `prod` profile via logstash-logback-encoder
- **Tracing**: `X-Request-Id` header threaded through all log lines

