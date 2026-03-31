package dev.ratel.util;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Manually-controlled clock for unit tests.
 * Advance time explicitly with {@link #advance(long)} or {@link #setNanos(long)}.
 */
public final class FakeClock implements Clock {

    private final AtomicLong nanos;

    public FakeClock(long initialNanos) {
        this.nanos = new AtomicLong(initialNanos);
    }

    public FakeClock() {
        this(0L);
    }

    @Override
    public long nowNanos() {
        return nanos.get();
    }

    /** Advance the clock by {@code deltaNanos} nanoseconds. */
    public void advance(long deltaNanos) {
        nanos.addAndGet(deltaNanos);
    }

    /** Jump the clock to an absolute nanosecond value. */
    public void setNanos(long absoluteNanos) {
        nanos.set(absoluteNanos);
    }
}
