package dev.ratel.algorithm;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed window counter rate limiter.
 *
 * <p>Time is divided into fixed-size windows. Each key gets {@code limit} requests
 * per window. When a window expires the counter resets to zero.
 *
 * <p>Known trade-off: up to 2× the limit can pass at a window boundary (burst at the
 * end of one window + burst at the start of the next). {@link SlidingWindowRateLimiter}
 * mitigates this with a weighted two-window approximation.
 *
 * <p>Thread-safety: per-key state is guarded by synchronized blocks on the
 * WindowState instance.
 */
public final class FixedWindowRateLimiter implements RateLimiter {

    private static final String ALGORITHM = "fixed_window";

    private final long limit;        // max requests per window
    private final long windowNanos;  // window duration in nanoseconds

    private final ConcurrentHashMap<String, WindowState> windows = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests   = new AtomicLong();
    private final AtomicLong allowedRequests = new AtomicLong();
    private final AtomicLong deniedRequests  = new AtomicLong();

    /**
     * @param limit         maximum requests allowed per window
     * @param windowSeconds window duration in seconds
     */
    public FixedWindowRateLimiter(long limit, long windowSeconds) {
        if (limit <= 0)         throw new IllegalArgumentException("limit must be > 0");
        if (windowSeconds <= 0) throw new IllegalArgumentException("windowSeconds must be > 0");
        this.limit       = limit;
        this.windowNanos = windowSeconds * 1_000_000_000L;
    }

    @Override
    public RateDecision tryAcquire(String key, long nowNanos) {
        totalRequests.incrementAndGet();

        WindowState state = windows.computeIfAbsent(key, k -> new WindowState(nowNanos));

        synchronized (state) {
            // Roll over to a new window if the current one has expired.
            if (nowNanos >= state.windowStart + windowNanos) {
                // Handle the case where multiple windows have elapsed (e.g. long idle period).
                long elapsed = nowNanos - state.windowStart;
                long windowsPassed = elapsed / windowNanos;
                state.windowStart += windowsPassed * windowNanos;
                state.count = 0;
            }

            if (state.count < limit) {
                state.count++;
                long remaining = limit - state.count;
                allowedRequests.incrementAndGet();
                return RateDecision.allow(remaining, ALGORITHM);
            }

            long retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision tryAcquireMulti(String key, long nowNanos, int tokens) {
        totalRequests.incrementAndGet();
        WindowState state = windows.computeIfAbsent(key, k -> new WindowState(nowNanos));
        synchronized (state) {
            if (nowNanos >= state.windowStart + windowNanos) {
                long elapsed = nowNanos - state.windowStart;
                long windowsPassed = elapsed / windowNanos;
                state.windowStart += windowsPassed * windowNanos;
                state.count = 0;
            }
            if (state.count + tokens <= limit) {
                state.count += tokens;
                allowedRequests.incrementAndGet();
                return RateDecision.allow(limit - state.count, ALGORITHM);
            }
            long retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            deniedRequests.incrementAndGet();
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public RateDecision peekAcquire(String key, long nowNanos, int tokens) {
        WindowState state = windows.computeIfAbsent(key, k -> new WindowState(nowNanos));
        synchronized (state) {
            // Roll over expired window — this is idempotent and resets count to 0.
            if (nowNanos >= state.windowStart + windowNanos) {
                long elapsed = nowNanos - state.windowStart;
                long windowsPassed = elapsed / windowNanos;
                state.windowStart += windowsPassed * windowNanos;
                state.count = 0;
            }
            if (state.count + tokens <= limit) {
                return RateDecision.allow(limit - state.count - tokens, ALGORITHM);
            }
            long retryAfterNanos = (state.windowStart + windowNanos) - nowNanos;
            return RateDecision.deny(retryAfterNanos, ALGORITHM);
        }
    }

    @Override
    public void evictExpired(long nowNanos) {
        // A window is expired when its counter is zero AND the window itself has passed.
        windows.entrySet().removeIf(entry -> {
            WindowState state = entry.getValue();
            synchronized (state) {
                return nowNanos >= state.windowStart + windowNanos && state.count == 0;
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
    // Per-key state
    // -------------------------------------------------------------------------

    private static final class WindowState {
        long count;
        long windowStart;

        WindowState(long windowStart) {
            this.count       = 0;
            this.windowStart = windowStart;
        }
    }
}
