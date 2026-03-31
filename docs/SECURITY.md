# Security Model

## API Key Tiers

### Check Key (`ROLE_CHECK`)
- Grants access to `POST /v1/check` only
- Scoped to a single tenant (the key maps to a `tenantId` in config)
- Suitable for service-to-service calls from applications being rate-limited

### Admin Key (`ROLE_ADMIN + ROLE_CHECK`)
- Single master key configured via `RATEL_ADMIN_KEY`
- Grants access to all endpoints: check, admin CRUD, actuator
- Should be held only by the operations/deployment pipeline

## Header

```
X-Api-Key: <key>
```

Keys are resolved by `ApiKeyAuthenticationFilter` before any endpoint is reached.
Requests without a valid key are rejected with `401 Unauthorized`.

## Key Storage and Comparison

```yaml
ratel:
  security:
    admin-key: ${RATEL_ADMIN_KEY}
    check-keys:
      <key-value>: <tenant-id>
      <key-value>: <tenant-id>
```

- All keys are **SHA-256 hashed at startup** — plaintext is not retained in memory.
- Admin key comparison uses `MessageDigest.isEqual` on the 32-byte digest — **constant-time**, immune to timing attacks.
- Check keys are looked up by hash — the comparison never operates on plaintext secrets.
- Keys longer than 512 bytes are rejected before hashing to prevent hash-computation DoS.

## Prometheus Scrape Access

Controlled by `ratel.security.prometheus-access`:

| Mode | Behaviour |
|------|-----------|
| `AUTH_REQUIRED` | Caller must present admin key |
| `INTERNAL_ONLY` | Always allowed — rely on network/firewall restrictions |
| `DISABLED` | Always denied (403) |

## Transport Security

Ratel does not terminate TLS itself. Deploy behind a TLS-terminating proxy (nginx, AWS ALB,
Envoy) in production. All keys travel in HTTP headers, so TLS is mandatory for production use.

## Tenant Isolation

Each check request carries a `tenantId` in the body. The security layer validates that:
1. The API key is valid
2. The key's bound tenant matches the `tenantId` in the request

Admin keys bypass tenant isolation and may query/modify any tenant's rules.

## Request Hardening

- **Body size limit**: requests with `Content-Length > 16 384 bytes` are rejected with `413` before any deserialization.
- **Jackson parser limits**: max string field length 4 096 chars; max JSON nesting depth 10 levels — prevents crafted payloads from consuming excessive memory even when `Content-Length` is omitted (chunked transfer).
- **Correlation ID sanitisation**: the `X-Request-Id` header is CRLF-stripped and truncated to 128 chars before being used in logs or echoed in responses — prevents log injection.

## Admin Audit Trail

Every rule mutation (create, update, delete) is logged at `INFO` level with:
- `action` — `rule.create`, `rule.upsert`, `rule.delete`
- `outcome` — `created`, `updated`, `deleted`, `conflict`, `not_found`
- `tenant`, `ruleId`, `algorithm`, `limit`, `windowSeconds`
- `actor` — the authenticated principal name (never the raw key)
- `requestId` — correlation ID for log tracing

Mutation counts are also emitted as the `ratel.admin.rule.mutations` Micrometer counter with `action` and `outcome` tags.
