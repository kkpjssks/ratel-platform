package dev.ratel.algorithm;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Token bucket rate limiter.
 *
 * <p>Each key maintains an independent bucket. Tokens accumulate at a fixed rate up to
 * {@code capacity}. Each allowed request consumes one token. Requests are denied when
 * the bucket is empty.
 *
 * <p>Thread-safety: per-key state is guarded by synchronized blocks on the BucketState
 * instance. ConcurrentHashMap ensures only one BucketState is ever created per key.
 */
public final class TokenBucketRateLimiter implements RateLimiter {

    private static final String ALGORITHM = "token_bucket";

    private final long capacity;
    private final double refillPerNano;   // tokens added per nanosecond

    private final ConcurrentHashMap<String, BucketState> buckets = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests   = new AtomicLong();
    private final AtomicLong allowedRequests = new AtomicLong();
    private final AtomicLong deniedRequests  = new AtomicLong();

    /**
     * @param capacity        maximum tokens a bucket can hold (also the initial fill level)
     * @param refillPerSecond tokens added per second (integer, for unit tests)
     */
    public TokenBucketRateLimiter(long capacity, long refillPerSecond) {
        if (capacity <= 0)        throw new IllegalArgumentException("capacity must be > 0");
        if (refillPerSecond <= 0) throw new IllegalArgumentException("refillPerSecond must be > 0");
        this.capacity      = capacity;
        this.refillPerNano = (double) refillPerSecond / 1_000_000_000L;
    }

    /**
     * Rule-semantics factory: bucket fills completely over exactly one window period,
     * matching {@code token_bucket.lua} semantics ({@code refill_per_ms = capacity / window_ms}).
     *
     * <p>Use this in production wiring — never pass {@code windowSeconds} directly as
     * {@code refillPerSecond}, which would produce a 36× rate error for typical rules.
     */
    public static TokenBucketRateLimiter forRule(long limitRequests, long windowSeconds) {
        if (limitRequests <= 0) throw new IllegalArgumentException("limitRequests must be > 0");
        if (windowSeconds  <= 0) throw new IllegalArgumentException("windowSeconds must be > 0");
        double refillPerNano = limitRequests / ((double) windowSeconds * 1_000_000_000L);
        return new TokenBucketRateLimiter(limitRequests, refillPerNano);
    }

    /** Private constructor that accepts a pre-computed nanosecond refill rate (preserves fractions). */
    private TokenBucketRateLimiter(long capacity, double refillPerNano) {
        this.capacity      = capacity;
        this.refillPerNano = refillPerNano;
    }

    @Override
    public RateDecision tryAcquire(String key, long nowNanos) {
        totalRequests.incrementAndGet();

        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(capacity, nowNanos));

        synchronized (state) {
            refill(state, nowNanos);

            if (state.tokens >= 1.0) {
                state.tokens -= 1.0;
                allowedRequests.incrementAndGet();
                return RateDecision.allow((long) state.tokens, ALGORITHM);
            }

            long retryAfterNanos = (long) ((1.0 - state.tokens) / refillPerNano);
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision tryAcquireMulti(String key, long nowNanos, int tokens) {
        totalRequests.incrementAndGet();
        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(capacity, nowNanos));
        synchronized (state) {
            refill(state, nowNanos);
            if (state.tokens >= tokens) {
                state.tokens -= tokens;
                allowedRequests.incrementAndGet();
                return RateDecision.allow((long) state.tokens, ALGORITHM);
            }
            long retryAfterNanos = (long) ((tokens - state.tokens) / refillPerNano);
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision peekAcquire(String key, long nowNanos, int tokens) {
        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(capacity, nowNanos));
        synchronized (state) {
            long elapsed = nowNanos - state.lastRefillNanos;
            double current = elapsed > 0
                    ? Math.min(capacity, state.tokens + elapsed * refillPerNano)
                    : state.tokens;
            if (current >= tokens) {
                return RateDecision.allow((long) (current - tokens), ALGORITHM);
            }
            long retryAfterNanos = (long) ((tokens - current) / refillPerNano);
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public void evictExpired(long nowNanos) {
        // A bucket is evictable when it would be at full capacity even after accounting
        // for the time that has passed — i.e. idle keys with a full bucket.
        buckets.entrySet().removeIf(entry -> {
            BucketState state = entry.getValue();
            synchronized (state) {
                long elapsed = nowNanos - state.lastRefillNanos;
                double projected = Math.min(capacity, state.tokens + elapsed * refillPerNano);
                // Only evict if the bucket is full AND has been idle for at least one full
                // refill cycle (meaning it hasn't been touched in a meaningful window).
                long fullRefillNanos = (long) (capacity / refillPerNano);
                return projected >= capacity && elapsed >= fullRefillNanos;
            }
        });
    }

    @Override
    public LimiterStats stats() {
        return new LimiterStats(
                ALGORITHM,
                buckets.size(),
                totalRequests.get(),
                allowedRequests.get(),
                deniedRequests.get()
        );
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void refill(BucketState state, long nowNanos) {
        long elapsed = nowNanos - state.lastRefillNanos;
        if (elapsed > 0) {
            state.tokens = Math.min(capacity, state.tokens + elapsed * refillPerNano);
            state.lastRefillNanos = nowNanos;
        }
    }

    // -------------------------------------------------------------------------
    // Per-key state
    // -------------------------------------------------------------------------

    private static final class BucketState {
        double tokens;
        long   lastRefillNanos;

        BucketState(double initialTokens, long nowNanos) {
            this.tokens          = initialTokens;
            this.lastRefillNanos = nowNanos;
        }
    }
}
