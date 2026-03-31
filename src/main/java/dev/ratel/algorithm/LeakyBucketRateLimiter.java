package dev.ratel.algorithm;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Leaky bucket rate limiter — virtual-time (meter) model.
 *
 * <p>Each key maintains a bucket whose water level rises with each request and
 * drains at a fixed leak rate. A request is allowed when adding one unit would
 * not exceed the bucket capacity; otherwise it is denied.
 *
 * <p>No background drain thread is used. The bucket is drained lazily on each
 * call to {@link #tryAcquire} based on elapsed wall-clock nanoseconds.
 *
 * <p>Compared to token bucket: token bucket refills discrete tokens and allows
 * bursts up to capacity; leaky bucket smooths output — excess requests are
 * dropped rather than queued, enforcing a strict output rate.
 *
 * <p>Thread-safety: per-key state is guarded by synchronized blocks on the
 * BucketState instance.
 */
public final class LeakyBucketRateLimiter implements RateLimiter {

    private static final String ALGORITHM = "leaky_bucket";

    private final long   capacity;       // max water level (burst size)
    private final double leakPerNano;    // units drained per nanosecond

    private final ConcurrentHashMap<String, BucketState> buckets = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests   = new AtomicLong();
    private final AtomicLong allowedRequests = new AtomicLong();
    private final AtomicLong deniedRequests  = new AtomicLong();

    /**
     * @param capacity       maximum bucket depth (burst tolerance)
     * @param leakPerSecond  steady-state throughput — requests drained per second (integer, for unit tests)
     */
    public LeakyBucketRateLimiter(long capacity, long leakPerSecond) {
        if (capacity <= 0)      throw new IllegalArgumentException("capacity must be > 0");
        if (leakPerSecond <= 0) throw new IllegalArgumentException("leakPerSecond must be > 0");
        this.capacity    = capacity;
        this.leakPerNano = (double) leakPerSecond / 1_000_000_000L;
    }

    /**
     * Rule-semantics factory: bucket drains completely over exactly one window period,
     * matching {@code leaky_bucket.lua} semantics ({@code leak_per_ms = capacity / window_ms}).
     *
     * <p>Use this in production wiring — never pass {@code windowSeconds} directly as
     * {@code leakPerSecond}.
     */
    public static LeakyBucketRateLimiter forRule(long limitRequests, long windowSeconds) {
        if (limitRequests <= 0) throw new IllegalArgumentException("limitRequests must be > 0");
        if (windowSeconds  <= 0) throw new IllegalArgumentException("windowSeconds must be > 0");
        double leakPerNano = limitRequests / ((double) windowSeconds * 1_000_000_000L);
        return new LeakyBucketRateLimiter(limitRequests, leakPerNano);
    }

    /** Private constructor that accepts a pre-computed nanosecond leak rate (preserves fractions). */
    private LeakyBucketRateLimiter(long capacity, double leakPerNano) {
        this.capacity    = capacity;
        this.leakPerNano = leakPerNano;
    }

    @Override
    public RateDecision tryAcquire(String key, long nowNanos) {
        totalRequests.incrementAndGet();

        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(nowNanos));

        synchronized (state) {
            drain(state, nowNanos);

            if (state.level + 1.0 <= capacity) {
                state.level += 1.0;
                long remaining = capacity - (long) Math.ceil(state.level);
                allowedRequests.incrementAndGet();
                return RateDecision.allow(Math.max(0, remaining), ALGORITHM);
            }

            // Time until the level drops by 1 unit at the current leak rate
            long retryAfterNanos = (long) (1.0 / leakPerNano);
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision tryAcquireMulti(String key, long nowNanos, int tokens) {
        totalRequests.incrementAndGet();
        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(nowNanos));
        synchronized (state) {
            drain(state, nowNanos);
            if (state.level + tokens <= capacity) {
                state.level += tokens;
                long remaining = Math.max(0, capacity - (long) Math.ceil(state.level));
                allowedRequests.incrementAndGet();
                return RateDecision.allow(remaining, ALGORITHM);
            }
            double excess = (state.level + tokens) - capacity;
            long retryAfterNanos = (long) (excess / leakPerNano);
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision peekAcquire(String key, long nowNanos, int tokens) {
        BucketState state = buckets.computeIfAbsent(key, k -> new BucketState(nowNanos));
        synchronized (state) {
            long elapsed = nowNanos - state.lastDrainNanos;
            double current = elapsed > 0
                    ? Math.max(0.0, state.level - elapsed * leakPerNano)
                    : state.level;
            if (current + tokens <= capacity) {
                long remaining = Math.max(0, capacity - (long) Math.ceil(current + tokens));
                return RateDecision.allow(remaining, ALGORITHM);
            }
            double excess = (current + tokens) - capacity;
            long retryAfterNanos = (long) (excess / leakPerNano);
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public void evictExpired(long nowNanos) {
        buckets.entrySet().removeIf(entry -> {
            BucketState state = entry.getValue();
            synchronized (state) {
                // Drain first, then evict if level has reached zero
                drain(state, nowNanos);
                return state.level <= 0.0;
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

    private void drain(BucketState state, long nowNanos) {
        long elapsed = nowNanos - state.lastDrainNanos;
        if (elapsed > 0) {
            state.level = Math.max(0.0, state.level - elapsed * leakPerNano);
            state.lastDrainNanos = nowNanos;
        }
    }

    // -------------------------------------------------------------------------
    // Per-key state
    // -------------------------------------------------------------------------

    private static final class BucketState {
        double level;           // current water level
        long   lastDrainNanos;

        BucketState(long nowNanos) {
            this.level          = 0.0;
            this.lastDrainNanos = nowNanos;
        }
    }
}
