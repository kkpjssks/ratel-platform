package dev.ratel.domain;

/**
 * Determines behaviour when the rate-limit backend is unavailable.
 *
 * <ul>
 *   <li>{@code FAIL_OPEN}   — allow the request (optimistic, availability-first)</li>
 *   <li>{@code FAIL_CLOSED} — deny the request (conservative, safety-first)</li>
 * </ul>
 */
public enum FailurePolicy {
    FAIL_OPEN,
    FAIL_CLOSED
}
