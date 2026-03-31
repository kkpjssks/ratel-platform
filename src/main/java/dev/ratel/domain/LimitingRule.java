package dev.ratel.domain;

/**
 * Immutable configuration for a single rate-limiting rule.
 *
 * <p>Rules are identified by {@code ruleId} scoped to a {@code tenantId}.
 * All limit/window values use SI units (requests per window, window in seconds).
 */
public record LimitingRule(
        String        ruleId,
        String        tenantId,
        AlgorithmType algorithm,
        long          limitRequests,
        long          windowSeconds,
        FailurePolicy failurePolicy
) {
    /** Maximum requests per window — mirrors the API-layer {@code @Max} constraint. */
    public static final long MAX_LIMIT_REQUESTS = 1_000_000L;
    /** Maximum window duration in seconds (24 h) — caps Redis key TTLs and refill math. */
    public static final long MAX_WINDOW_SECONDS = 86_400L;

    public LimitingRule {
        if (limitRequests <= 0)                   throw new IllegalArgumentException("limitRequests must be > 0");
        if (limitRequests > MAX_LIMIT_REQUESTS)   throw new IllegalArgumentException("limitRequests must be <= " + MAX_LIMIT_REQUESTS);
        if (windowSeconds <= 0)                   throw new IllegalArgumentException("windowSeconds must be > 0");
        if (windowSeconds > MAX_WINDOW_SECONDS)   throw new IllegalArgumentException("windowSeconds must be <= " + MAX_WINDOW_SECONDS);
    }
}
