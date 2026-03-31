package dev.ratel.domain;

/**
 * Result of a single rate-limit evaluation.
 *
 * <h3>Field semantics</h3>
 * <dl>
 *   <dt>{@code allowed}</dt>
 *   <dd>{@code true} if the request may proceed; {@code false} if it should be rejected.</dd>
 *
 *   <dt>{@code algorithm}</dt>
 *   <dd>Lower-case name of the algorithm that produced this decision (e.g. {@code "token_bucket"}).
 *       {@code "none"} when the decision was produced by a failure-policy fallback.</dd>
 *
 *   <dt>{@code remaining}</dt>
 *   <dd>Estimated tokens/capacity remaining <em>after</em> this request.
 *       {@code 0} when denied. {@link Long#MAX_VALUE} for {@code fail-open} decisions —
 *       callers should treat this as "unknown, assume unlimited".</dd>
 *
 *   <dt>{@code retryAfterMs}</dt>
 *   <dd>Milliseconds until the caller may retry. Meaningful only when {@code allowed == false}.
 *       {@code 0} for allowed decisions.
 *       {@code -1} is a sentinel used by {@code fail-closed} decisions — no meaningful retry
 *       hint can be computed when the backend is unreachable; callers should <em>not</em>
 *       emit a {@code Retry-After} header for this value.</dd>
 *
 *   <dt>{@code backend}</dt>
 *   <dd>Which store served the decision: {@code "redis"}, {@code "memory"},
 *       {@code "fail-open"}, or {@code "fail-closed"}. Use to detect degraded operation.</dd>
 * </dl>
 */
public record RateDecision(
        boolean allowed,
        String  algorithm,
        long    remaining,
        long    retryAfterMs,
        String  ruleId,
        String  backend,
        String  requestId
) {
    public static RateDecision allowed(String algorithm, long remaining,
                                       String ruleId, String backend, String requestId) {
        return new RateDecision(true, algorithm, remaining, 0L, ruleId, backend, requestId);
    }

    public static RateDecision denied(String algorithm, long retryAfterMs,
                                      String ruleId, String backend, String requestId) {
        return new RateDecision(false, algorithm, 0L, retryAfterMs, ruleId, backend, requestId);
    }

    /** Failure-open fallback: allowed, {@code remaining=Long.MAX_VALUE}, {@code retryAfterMs=0}. */
    public static RateDecision failOpen(String ruleId, String requestId) {
        return new RateDecision(true, "none", Long.MAX_VALUE, 0L, ruleId, "fail-open", requestId);
    }

    /**
     * Failure-closed fallback: denied, {@code retryAfterMs=-1} (sentinel — no retry hint).
     * Callers must not emit a {@code Retry-After} header when they observe this sentinel.
     */
    public static RateDecision failClosed(String ruleId, String requestId) {
        return new RateDecision(false, "none", 0L, -1L, ruleId, "fail-closed", requestId);
    }
}
