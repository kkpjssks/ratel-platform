package dev.ratel.domain;

/**
 * Supported rate-limiting algorithms.
 *
 * <p>Choose based on your burst tolerance and fairness requirements:
 * <ul>
 *   <li>Most APIs: {@link #TOKEN_BUCKET} — allows short bursts, refills smoothly.</li>
 *   <li>Hard quota per interval: {@link #FIXED_WINDOW} — simplest, but allows a 2× burst
 *       at the window boundary (end of one window + start of the next).</li>
 *   <li>Smooth quota with no boundary burst: {@link #SLIDING_WINDOW} — uses a weighted
 *       two-window approximation; slightly higher Redis memory than fixed window.</li>
 *   <li>Strict constant-rate output: {@link #LEAKY_BUCKET} — any burst is absorbed into
 *       the bucket; requests beyond capacity are rejected immediately.</li>
 * </ul>
 */
public enum AlgorithmType {

    /**
     * Token bucket — tokens refill at a constant rate up to {@code limitRequests} capacity.
     * Callers that arrive when tokens are available are served immediately; excess requests
     * are denied with a {@code retryAfterMs} hint indicating when the next token arrives.
     *
     * <p>Best for: general-purpose APIs that should absorb short bursts but still bound
     * average throughput.
     */
    TOKEN_BUCKET,

    /**
     * Fixed window counter — counts requests in discrete, non-overlapping time buckets of
     * {@code windowSeconds} duration. The counter resets at the start of each window.
     *
     * <p>Simplest algorithm; lowest Redis overhead (single counter key per window slot).
     * Caveat: a client can make up to {@code 2 × limitRequests} calls in a short period
     * by sending {@code limitRequests} just before a window ends and again just after it resets.
     *
     * <p>Best for: admin/batch endpoints where the 2× boundary burst is acceptable.
     */
    FIXED_WINDOW,

    /**
     * Sliding window (two-window weighted approximation) — estimates the request count over
     * the last {@code windowSeconds} using a weighted blend of the current and previous window
     * counters. Eliminates the 2× boundary burst of the fixed window.
     *
     * <p>Slightly higher Redis memory than {@link #FIXED_WINDOW} (two counter keys) but
     * still O(1) per request.
     *
     * <p>Best for: public APIs where consistent fairness across window boundaries matters.
     */
    SLIDING_WINDOW,

    /**
     * Leaky bucket — models a bucket that drains at a constant rate ({@code limitRequests}
     * per {@code windowSeconds}). Incoming requests add to the bucket level; requests that
     * would overflow the bucket are denied immediately.
     *
     * <p>Enforces a strict, steady output rate regardless of burst patterns. Unlike
     * {@link #TOKEN_BUCKET}, burst capacity is not accumulated during quiet periods.
     *
     * <p>Best for: downstream services that need a guaranteed constant input rate
     * (e.g. payment processors, third-party integrations with strict SLAs).
     */
    LEAKY_BUCKET
}
