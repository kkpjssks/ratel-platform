package dev.ratel.util;

/**
 * Thin abstraction over time, enabling deterministic unit tests via a fake implementation.
 */
public interface Clock {
    /** Returns current time in nanoseconds. */
    long nowNanos();
}
