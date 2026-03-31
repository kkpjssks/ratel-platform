package dev.ratel.algorithm;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Approximate sliding window counter rate limiter.
 *
 * <p>Maintains two fixed windows (current and previous). The estimated request count
 * for the sliding window is:
 * <pre>
 *   estimate = previousCount × (1 − elapsedFraction) + currentCount
 * </pre>
 * where {@code elapsedFraction = (now − windowStart) / windowDuration}.
 *
 * <p>This is an approximation: it assumes requests in the previous window were
 * uniformly distributed. In practice this is accurate enough for most workloads
 * and avoids storing per-request timestamps.
 *
 * <p>Thread-safety: per-key state is guarded by synchronized blocks on the
 * SlideState instance.
 */
public final class SlidingWindowRateLimiter implements RateLimiter {

    private static final String ALGORITHM = "sliding_window";

    private final long   limit;
    private final long   windowNanos;

    private final ConcurrentHashMap<String, SlideState> windows = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests   = new AtomicLong();
    private final AtomicLong allowedRequests = new AtomicLong();
    private final AtomicLong deniedRequests  = new AtomicLong();

    /**
     * @param limit         maximum requests allowed in any sliding window
     * @param windowSeconds window duration in seconds
     */
    public SlidingWindowRateLimiter(long limit, long windowSeconds) {
        if (limit <= 0)         throw new IllegalArgumentException("limit must be > 0");
        if (windowSeconds <= 0) throw new IllegalArgumentException("windowSeconds must be > 0");
        this.limit       = limit;
        this.windowNanos = windowSeconds * 1_000_000_000L;
    }

    @Override
    public RateDecision tryAcquire(String key, long nowNanos) {
        totalRequests.incrementAndGet();

        SlideState state = windows.computeIfAbsent(key, k -> new SlideState(nowNanos));

        synchronized (state) {
            rolloverIfNeeded(state, nowNanos);

            double elapsedFraction = (double)(nowNanos - state.windowStart) / windowNanos;
            double estimate = state.previousCount * (1.0 - elapsedFraction) + state.currentCount;

            if (estimate + 1.0 <= limit) {
                state.currentCount++;
                long remaining = (long)(limit - estimate - 1.0);
                allowedRequests.incrementAndGet();
                return RateDecision.allow(Math.max(0, remaining), ALGORITHM);
            }

            // Approximate wait: time until the weighted previous contribution drops
            // enough to make room for one more request.
            // Solve: previousCount × (1 − f) + currentCount = limit − 1
            // → f = 1 − (limit − 1 − currentCount) / previousCount
            long retryAfterNanos = 0L;
            if (state.previousCount > 0) {
                double targetFraction = 1.0 - (double)(limit - 1 - state.currentCount) / state.previousCount;
                targetFraction = Math.max(elapsedFraction, Math.min(1.0, targetFraction));
                long targetElapsed = (long)(targetFraction * windowNanos);
                retryAfterNanos = Math.max(0L, targetElapsed - (nowNanos - state.windowStart));
            } else {
                // No previous window data — wait until current window resets
                retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            }

            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision tryAcquireMulti(String key, long nowNanos, int tokens) {
        totalRequests.incrementAndGet();
        SlideState state = windows.computeIfAbsent(key, k -> new SlideState(nowNanos));
        synchronized (state) {
            rolloverIfNeeded(state, nowNanos);
            double elapsedFraction = (double) (nowNanos - state.windowStart) / windowNanos;
            double estimate = state.previousCount * (1.0 - elapsedFraction) + state.currentCount;
            if (estimate + tokens <= limit) {
                state.currentCount += tokens;
                long remaining = Math.max(0L, (long) (limit - estimate - tokens));
                allowedRequests.incrementAndGet();
                return RateDecision.allow(remaining, ALGORITHM);
            }
            long retryAfterNanos;
            if (state.previousCount > 0) {
                double targetFraction = 1.0 - (double) (limit - tokens - state.currentCount) / state.previousCount;
                targetFraction = Math.max(elapsedFraction, Math.min(1.0, targetFraction));
                long targetElapsed = (long) (targetFraction * windowNanos);
                retryAfterNanos = Math.max(0L, targetElapsed - (nowNanos - state.windowStart));
            } else {
                retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            }
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision peekAcquire(String key, long nowNanos, int tokens) {
        SlideState state = windows.computeIfAbsent(key, k -> new SlideState(nowNanos));
        synchronized (state) {
            rolloverIfNeeded(state, nowNanos);
            double elapsedFraction = (double) (nowNanos - state.windowStart) / windowNanos;
            double estimate = state.previousCount * (1.0 - elapsedFraction) + state.currentCount;
            if (estimate + tokens <= limit) {
                long remaining = Math.max(0L, (long) (limit - estimate - tokens));
                return RateDecision.allow(remaining, ALGORITHM);
            }
            long retryAfterNanos;
            if (state.previousCount > 0) {
                double targetFraction = 1.0 - (double) (limit - tokens - state.currentCount) / state.previousCount;
                targetFraction = Math.max(elapsedFraction, Math.min(1.0, targetFraction));
                long targetElapsed = (long) (targetFraction * windowNanos);
                retryAfterNanos = Math.max(0L, targetElapsed - (nowNanos - state.windowStart));
            } else {
                retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            }
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public void evictExpired(long nowNanos) {
        windows.entrySet().removeIf(entry -> {
            SlideState state = entry.getValue();
            synchronized (state) {
                // Evict if both windows are empty and the current window has passed
                return state.currentCount == 0
                        && state.previousCount == 0
                        && nowNanos >= state.windowStart + windowNanos;
            }
        });
    }

    @Override
    public LimiterStats stats() {
        return new LimiterStats(
                ALGORITHM,
                windows.size(),
                totalRequests.get(),
                allowedRequests.get(),
                deniedRequests.get()
        );
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void rolloverIfNeeded(SlideState state, long nowNanos) {
        if (nowNanos < state.windowStart + windowNanos) {
            return; // still within current window
        }

        long elapsed      = nowNanos - state.windowStart;
        long windowsPassed = elapsed / windowNanos;

        if (windowsPassed == 1) {
            // Common case: moved into the next window
            state.previousCount = state.currentCount;
        } else {
            // Two or more windows elapsed — previous window is fully expired
            state.previousCount = 0;
        }
        state.currentCount  = 0;
        state.windowStart  += windowsPassed * windowNanos;
    }

    // -------------------------------------------------------------------------
    // Per-key state
    // -------------------------------------------------------------------------

    private static final class SlideState {
        long previousCount;
        long currentCount;
        long windowStart;

        SlideState(long windowStart) {
            this.previousCount = 0;
            this.currentCount  = 0;
            this.windowStart   = windowStart;
        }
    }
}
