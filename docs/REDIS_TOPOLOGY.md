# Redis Topology Support

## Overview

Ratel uses [Lettuce](https://lettuce.io) for Redis connectivity. All topologies supported by Lettuce are theoretically reachable, but only the configurations below have been tested and are honestly claimed as supported.

---

## Standalone (fully supported)

The default and most-tested topology.

```bash
export RATEL_REDIS_URI=redis://localhost:6379
```

With authentication:

```bash
export RATEL_REDIS_URI=redis://username:password@host:6379
```

---

## Redis Sentinel (supported, untested in production)

Lettuce supports Sentinel natively. Use a `redis-sentinel://` URI:

```bash
export RATEL_REDIS_URI=redis-sentinel://sentinel1:26379,sentinel2:26379,sentinel3:26379?masterId=mymaster
```

All four rate-limiting algorithms work correctly with Sentinel. Failover is handled by Lettuce transparently — in-flight Lua scripts that fail during failover will trigger the configured failure policy (FAIL_OPEN or FAIL_CLOSED).

**Honest caveat**: this topology has not been end-to-end tested in this codebase. Lettuce's Sentinel support is mature, but if you rely on this topology in production, add your own Sentinel IT tests before deploying.

---

## Redis Cluster (conditionally supported)

All algorithms are cluster-safe, but the implementation details matter:

### Single-key algorithms (TOKEN_BUCKET, FIXED_WINDOW, LEAKY_BUCKET)

These use exactly one Redis key per (tenant, rule, user-key) triplet. Single-key Lua scripts are inherently cluster-safe — Redis routes them to the correct node.

### Sliding window (cluster-safe via hash tags)

The sliding window algorithm reads two keys (current window and previous window) in a single Lua transaction. In Redis Cluster, multi-key operations require all keys to reside on the same hash slot.

Both keys share a cluster hash tag built from the stable key material:

```
ratel:{tenantId:ruleId:sanitizedKey}:sw:<epoch>
         ↑─────── hash tag ────────↑  ↑ varies
```

Redis Cluster hashes only the content inside `{...}`, so both window keys always map to the same slot, preventing `CROSSSLOT` errors.

**Important**: user-supplied keys are sanitized before embedding — colons (`:`) and curly braces (`{`, `}`) are replaced with `_`. This prevents user input from injecting or breaking hash tags. Hash tags are exclusively controlled by the key builder.

### Cluster URI

```bash
export RATEL_REDIS_URI=redis://node1:6379,node2:6379,node3:6379
```

**Honest caveat**: cluster support has not been end-to-end tested in this codebase. The hash tag logic is correct by construction (verified by unit tests in `RedisKeyBuilderTest` and IT tests that check key structure), but cluster-mode integration tests are not included. Validate in a staging cluster before production use.

---

## TLS (supported)

Use a `rediss://` (note: double-s) URI:

```bash
export RATEL_REDIS_URI=rediss://host:6380
```

With authentication and TLS:

```bash
export RATEL_REDIS_URI=rediss://username:password@host:6380
```

Lettuce handles the TLS handshake. Certificate validation uses the JVM's default trust store. To use a custom CA, set JVM trust store properties at startup:

```bash
java -Djavax.net.ssl.trustStore=/path/to/truststore.jks \
     -Djavax.net.ssl.trustStorePassword=<password> \
     -jar ratel-platform.jar
```

---

## Connection Management

One `StatefulRedisConnection` is shared across all rate-limit evaluations and health checks (Lettuce multiplexes all commands over a single Netty channel). Key ClientOptions applied at startup:

| Option | Value | Reason |
|--------|-------|--------|
| `disconnectedBehavior` | `REJECT_COMMANDS` | Fail-fast during Redis outage; prevents unbounded in-memory command queue |
| `requestQueueSize` | `128` | Caps backlog; overflow throws `RedisException` → triggers failure policy |
| `autoReconnect` | `true` | Reconnects automatically after connection loss |
| TCP keepalive | enabled | Detects half-open connections and triggers reconnect |

---

## What Is NOT Supported

| Feature | Status |
|---------|--------|
| In-memory fallback during Redis outage | Not implemented. Use `FAIL_OPEN` or `FAIL_CLOSED` policy. |
| Hot key rotation without restart | Not supported. Keys are hashed at startup. |
| Multiple Redis databases (`SELECT n`) | Not tested. Use separate Redis instances for isolation instead. |
| Redis Stack / RedisJSON / RedisTimeSeries modules | Not used. Plain Redis 6+ is sufficient. |
