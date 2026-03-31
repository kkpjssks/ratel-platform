package dev.ratel.domain;

/**
 * Port for the rate-limit evaluation engine.
 *
 * <p>Implementations:
 * <ul>
 *   <li>{@link dev.ratel.backend.InMemoryLimiterBackend} — single-node, used in the test profile</li>
 *   <li>{@link dev.ratel.backend.redis.RedisLimiterBackend} — distributed Lua scripts, used in all other profiles</li>
 * </ul>
 *
 * @see RateDecision
 */
public interface LimiterBackend {

    /**
     * Evaluates whether the request identified by {@code key} is allowed under {@code rule}.
     *
     * @param rule    the rule to evaluate
     * @param key     the entity being rate-limited (e.g. user ID, IP)
     * @param tokens  number of tokens to consume (usually 1)
     * @param dryRun  if true, evaluate without consuming tokens
     * @param requestId correlation ID for tracing
     * @return decision — never null
     */
    RateDecision evaluate(LimitingRule rule, String key, int tokens,
                          boolean dryRun, String requestId);

    /** Human-readable backend name used in {@link RateDecision#backend()}. */
    String backendName();

    /**
     * Invalidates any cached state for a rule (e.g. after a config update or delete).
     *
     * <p>Default is a no-op — backends that hold no per-rule cache (e.g. Redis) can ignore this.
     */
    default void evict(String tenantId, String ruleId) {}
}
