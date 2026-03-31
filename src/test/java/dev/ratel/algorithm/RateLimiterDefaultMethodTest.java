package dev.ratel.algorithm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the default {@link RateLimiter#tryAcquireMulti} implementation.
 *
 * <p>All four concrete implementations override {@code tryAcquireMulti} with O(1)
 * batch logic. The default method is a safety-net fallback for custom implementations
 * that only implement {@link RateLimiter#tryAcquire}. These tests exercise every branch
 * of the default using a minimal anonymous implementation.
 */
class RateLimiterDefaultMethodTest {

    /** Builds a minimal RateLimiter that uses the default tryAcquireMulti. */
    private static RateLimiter limitedLimiter(int capacity) {
        return new RateLimiter() {
            private int used = 0;

            @Override
            public RateDecision tryAcquire(String key, long nowNanos) {
                if (used < capacity) {
                    used++;
                    return RateDecision.allow(capacity - used, "test");
                }
                return RateDecision.deny(1_000_000_000L, "test");
            }

            @Override
            public RateDecision peekAcquire(String key, long nowNanos, int tokens) {
                int room = capacity - used;
                return room >= tokens
                        ? RateDecision.allow(room - tokens, "test")
                        : RateDecision.deny(1_000_000_000L, "test");
            }

            @Override
            public void evictExpired(long nowNanos) {}

            @Override
            public LimiterStats stats() {
                return new LimiterStats("test", 0, used, used, 0);
            }
        };
    }

    // ── All tokens allowed ────────────────────────────────────────────────────

    @Test
    void defaultMulti_allAllowed_returnsLastAllowedDecision() {
        RateLimiter limiter = limitedLimiter(10);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 3);
        assertTrue(d.allowed(), "all 3 tokens should be allowed (capacity=10)");
        assertEquals(7, d.remainingTokens(), "remaining = 10 - 3 = 7");
    }

    // ── Denied on the first token ─────────────────────────────────────────────

    @Test
    void defaultMulti_deniedImmediately_returnsEarlyDenial() {
        RateLimiter limiter = limitedLimiter(0); // capacity=0 → always denies
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 3);
        assertFalse(d.allowed(), "capacity=0 must deny immediately");
        assertTrue(d.retryAfterNanos() > 0);
    }

    // ── Denied partway through ────────────────────────────────────────────────

    @Test
    void defaultMulti_deniedPartway_returnsEarlyDenialDecision() {
        RateLimiter limiter = limitedLimiter(1); // allows 1, then denies
        // Requesting 3 tokens: first is allowed, second is denied → early return
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 3);
        assertFalse(d.allowed(), "second token must be denied — early return expected");
    }

    // ── Zero tokens (edge case: tokens=0 makes last==null) ───────────────────

    @Test
    void defaultMulti_zeroTokens_fallsBackToSingleAcquire() {
        // tokens=0 → loop does not execute → last==null → falls back to tryAcquire
        RateLimiter limiter = limitedLimiter(5);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 0);
        // The fallback tryAcquire runs and allows the single-token request
        assertTrue(d.allowed(), "zero-token request falls back to tryAcquire — should be allowed");
    }
}
