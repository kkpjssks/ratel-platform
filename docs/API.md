# Ratel API Reference

## Authentication

All endpoints require an `X-Api-Key` header.

```
X-Api-Key: <your-api-key>
```

Two key tiers:
- **Check key** — access to `POST /v1/check` only
- **Admin key** — access to all endpoints including `/v1/admin/**` and `/actuator/**`

---

## POST /v1/check

Evaluate whether a request is allowed under a rule.

### Request

```json
{
  "tenantId": "acme",
  "key": "user:42",
  "ruleId": "api-default",
  "tokens": 1,
  "dryRun": false
}
```

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `tenantId` | string | yes | Tenant identifier (max 128 chars) |
| `key` | string | yes | Entity being rate-limited: user ID, IP, etc. (max 512 chars) |
| `ruleId` | string | yes | Pre-configured rule to evaluate (max 128 chars) |
| `tokens` | integer | no | Tokens to consume (default: 1, min: 1, max: 1000) |
| `dryRun` | boolean | no | If true, evaluate without consuming tokens (default: false) |

### Response — 200 Allowed

```json
{
  "allowed": true,
  "algorithm": "token_bucket",
  "remaining": 99,
  "retryAfterMs": 0,
  "ruleId": "api-default",
  "backend": "redis",
  "requestId": "550e8400-e29b-41d4-a716-446655440000"
}
```

### Response — 429 Rate Limited

```json
{
  "allowed": false,
  "algorithm": "token_bucket",
  "remaining": 0,
  "retryAfterMs": 45000,
  "ruleId": "api-default",
  "backend": "redis",
  "requestId": "550e8400-e29b-41d4-a716-446655440001"
}
```

### Response Headers

| Header | On | Description |
|--------|----|-------------|
| `X-RateLimit-Limit` | 200, 429 | Configured limit for the rule |
| `X-RateLimit-Remaining` | 200, 429 (normal) | Tokens remaining — **omitted** when backend is in fail-open/fail-closed mode |
| `X-RateLimit-Reset` | 200, 429 (normal) | Unix epoch seconds when the window resets — **omitted** in degraded mode |
| `Retry-After` | 429 | Seconds until retry; omitted for fail-closed (no meaningful estimate) |
| `X-Request-Id` | all | Echoed or generated correlation ID (CRLF-stripped, max 128 chars) |

### Error Responses

| Status | Reason |
|--------|--------|
| 400 | Validation failure, malformed JSON, or field value exceeds parser limits |
| 401 | Missing or invalid API key |
| 403 | Key not authorised for this tenant |
| 404 | Rule not found |
| 413 | Request body exceeds 16 384 bytes |
| 429 | Rate limit exceeded (also returned for fail-closed backend failures) |

---

## GET /v1/admin/rules/{tenantId}

List all rules for a tenant. Requires admin key.

**Response 200:**
```json
[
  {"ruleId":"api-default","tenantId":"acme","algorithm":"TOKEN_BUCKET","limitRequests":100,"windowSeconds":60,"failurePolicy":"FAIL_OPEN"}
]
```

---

## GET /v1/admin/rules/{tenantId}/{ruleId}

Get a single rule by ID. Returns 404 if the rule does not exist.

---

## POST /v1/admin/rules/{tenantId}

Create a rule. Returns **409 Conflict** if a rule with the same `ruleId` already exists
for this tenant — use `PUT` to update.

**Request:**
```json
{"ruleId":"api-default","algorithm":"TOKEN_BUCKET","limitRequests":100,"windowSeconds":60}
```

**Response 201:**
```json
{"ruleId":"api-default","tenantId":"acme","algorithm":"TOKEN_BUCKET","limitRequests":100,"windowSeconds":60,"failurePolicy":"FAIL_OPEN"}
```

| Field | Type | Required | Constraints |
|-------|------|----------|-------------|
| `ruleId` | string | yes | max 128 chars |
| `algorithm` | enum | yes | `TOKEN_BUCKET` \| `FIXED_WINDOW` \| `SLIDING_WINDOW` \| `LEAKY_BUCKET` |
| `limitRequests` | integer | yes | 1–1,000,000 |
| `windowSeconds` | integer | yes | 1–86400 |
| `failurePolicy` | enum | no | `FAIL_OPEN` (default) \| `FAIL_CLOSED` |

---

## PUT /v1/admin/rules/{tenantId}/{ruleId}

Upsert a rule — idempotent create-or-update. Returns **201** on creation, **200** on update.
The `ruleId` and `tenantId` come from the path; omit them from the body.

**Request:**
```json
{"algorithm":"FIXED_WINDOW","limitRequests":50,"windowSeconds":30}
```

---

## DELETE /v1/admin/rules/{tenantId}/{ruleId}

Delete a rule. Returns **204** on success, **404** if the rule does not exist.

---

## GET /actuator/health

Spring Boot health endpoint. Returns component status including Redis connectivity.

## GET /actuator/prometheus

Prometheus metrics scrape endpoint. Access controlled by `ratel.security.prometheus-access`.
