package dev.ratel.algorithm;

/**
 * Common contract for all rate-limiting algorithms.
 *
 * <p>Implementations must be thread-safe. All time values use nanoseconds
 * to allow high-resolution testing with a fake clock.
 */
public interface RateLimiter {

    /**
     * Attempt to acquire one token/slot for {@code key} at time {@code nowNanos}.
     *
     * @param key      client identifier (e.g. "user:123", "ip:10.0.0.1")
     * @param nowNanos current time in nanoseconds (use {@link dev.ratel.util.Clock#nowNanos()})
     * @return decision containing allowed flag, remaining capacity, and retry hint
     */
    RateDecision tryAcquire(String key, long nowNanos);

    /**
     * Atomically attempt to acquire {@code tokens} tokens for {@code key} at
     * {@code nowNanos}, consuming them if allowed.
     *
     * <p>Implementations must override this with O(1) batch logic. The default
     * implementation falls back to calling {@link #tryAcquire} {@code tokens} times
     * and is provided only as a safety net for future custom implementations.
     *
     * @param key      client identifier
     * @param nowNanos current time in nanoseconds
     * @param tokens   number of tokens to consume (must be &ge; 1)
     * @return decision — never null
     */
    default RateDecision tryAcquireMulti(String key, long nowNanos, int tokens) {
        RateDecision last = null;
        for (int i = 0; i < tokens; i++) {
            last = tryAcquire(key, nowNanos);
            if (!last.allowed()) return last;
        }
        return last != null ? last : tryAcquire(key, nowNanos);
    }

    /**
     * Evaluate whether {@code tokens} tokens could be acquired for {@code key} at
     * {@code nowNanos} WITHOUT mutating any limiter state.
     *
     * <p>This is the correct implementation of dry-run: it reflects actual current
     * limiter state rather than returning a conservative placeholder, and is safe to
     * call any number of times without side effects. Rolling over expired windows is
     * permitted — that mutation is idempotent and would occur on the next real acquire
     * regardless.
     *
     * @param key      client identifier
     * @param nowNanos current time in nanoseconds
     * @param tokens   number of tokens to hypothetically acquire (must be &ge; 1)
     * @return decision that mirrors what {@link #tryAcquire} would return for {@code tokens} calls
     */
    RateDecision peekAcquire(String key, long nowNanos, int tokens);

    /**
     * Remove state for keys whose windows/buckets have fully expired.
     * Called periodically to prevent unbounded memory growth.
     *
     * @param nowNanos current time in nanoseconds
     */
    void evictExpired(long nowNanos);

    /**
     * Return a snapshot of current statistics.
     */
    LimiterStats stats();
}
