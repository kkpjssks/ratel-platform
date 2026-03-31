package dev.ratel.util;

/**
 * Production clock backed by {@link System#nanoTime()}.
 *
 * @deprecated Use Spring-managed beans and inject {@code java.time.Clock} instead.
 *             This singleton is retained for backward-compat with legacy algorithm tests.
 */
@Deprecated(since = "1.0.0", forRemoval = true)
public final class SystemClock implements Clock {

    public static final SystemClock INSTANCE = new SystemClock();

    private SystemClock() {}

    @Override
    public long nowNanos() {
        return System.nanoTime();
    }
}
