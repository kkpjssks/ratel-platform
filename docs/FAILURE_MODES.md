# Failure Modes

## Redis Unavailability

When the Redis backend cannot be reached (connection refused, timeout, network partition):

```
Request arrives
      │
      ▼
 Redis available? ──yes──▶ Normal evaluation → 200 / 429
      │
      no
      │
      ▼
 FailurePolicy?
      │
      ├─ FAIL_OPEN  ──▶ Allow request  (200, backend: "fail-open")
      │                 Emit: ratel.backend.failure{policy="fail-open"}
      │
      └─ FAIL_CLOSED ─▶ Deny request   (429, backend: "fail-closed")
                        Emit: ratel.backend.failure{policy="fail-closed"}
```

### Choosing a policy

| Policy | Use when |
|--------|----------|
| `FAIL_OPEN` | Availability is more important than strict enforcement (most APIs) |
| `FAIL_CLOSED` | Security-critical endpoints where a burst during outage is unacceptable |

### Per-rule overrides

`FailurePolicy` is set per `LimitingRule`, so different rules can have different policies
within the same deployment.

## Circuit Breaker (Sustained Outage Fast-Path)

During a sustained Redis outage every request that hits Redis waits for the full
`RATEL_REDIS_COMMAND_TIMEOUT_MS` before the failure policy is applied. Under high traffic this
creates a thread pile-up proportional to `req/s × timeout_ms`. The built-in half-open circuit
breaker prevents this:

```
Consecutive failures ≥ 5
          │
          ▼
    Circuit OPEN ──────────────────────────────────────────────────────────┐
          │                                                                 │
   (short-circuits immediately — no Redis I/O)                             │
          │                                                                 │
          ▼                                                                 │
  Apply failure policy                                              (probe fails)
  Emit: ratel.backend.failure{policy="fail-open|fail-closed"}             │
          │                                                                 │
    After 10 seconds                                                        │
          │                                                                 │
          ▼                                                                 │
   ONE probe request ──► Redis available? ──yes──► Circuit CLOSED ◄────────┘
                                          └─no──► Circuit re-OPEN (10 s probe)
```

**Thresholds**: 5 consecutive failures to open; 10 s probe interval. These are hardcoded
constants (`CB_FAILURE_THRESHOLD`, `CB_PROBE_INTERVAL_MS`) in `RedisLimiterBackend`.

**Observability**:
- `ratel.redis.circuit.transitions{state="open"}` — incremented when circuit opens
- `ratel.redis.circuit.transitions{state="closed"}` — incremented when probe succeeds

**Log signals**:
- `WARN  Redis circuit OPEN after N consecutive failures` — circuit opened
- `INFO  Redis circuit CLOSED — probe succeeded, normal operation resumed` — recovered

## Redis Timeout vs Connection Failure

Both are treated the same way — any exception from the backend triggers the failure policy.
The distinction is logged at `WARN` level with the exception class for diagnosis.

## In-Memory Fallback (Not Implemented)

An optional in-memory shadow limiter that activates during Redis outages would allow
continued enforcement with eventual-consistency guarantees. This is not currently implemented —
the failure policy (`FAIL_OPEN` / `FAIL_CLOSED`) is the only fallback mechanism.
