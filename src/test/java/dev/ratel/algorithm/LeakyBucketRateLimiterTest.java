package dev.ratel.algorithm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LeakyBucketRateLimiterTest {

    private static final long SEC = 1_000_000_000L;

    // -------------------------------------------------------------------------
    // Queue fill — allows up to capacity
    // -------------------------------------------------------------------------

    @Test
    void allowsRequestsUpToCapacity() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(3, 1);
        long now = 0L;

        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("key", now).allowed(),
                    "request " + i + " should fill the bucket");
        }
    }

    @Test
    void deniesWhenBucketFull() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("key", now);
        limiter.tryAcquire("key", now);

        RateDecision denied = limiter.tryAcquire("key", now);
        assertFalse(denied.allowed());
        assertEquals("leaky_bucket", denied.algorithm());
        assertEquals(0L, denied.remainingTokens());
    }

    // -------------------------------------------------------------------------
    // Drain over time
    // -------------------------------------------------------------------------

    @Test
    void drainOverTimeAllowsNewRequests() {
        // capacity=2, leak=2/s → drains 1 unit per 0.5s
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 2);
        long t0 = 0L;

        limiter.tryAcquire("key", t0); // level=1
        limiter.tryAcquire("key", t0); // level=2 (full)
        assertFalse(limiter.tryAcquire("key", t0).allowed());

        // Advance 0.5s → level drained by 1 → level=1 → room for 1 more
        long t1 = t0 + SEC / 2;
        assertTrue(limiter.tryAcquire("key", t1).allowed());
        assertFalse(limiter.tryAcquire("key", t1).allowed()); // level=2 again
    }

    @Test
    void fullDrainAfterSufficientTime() {
        // capacity=3, leak=3/s → full drain in 1s
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(3, 3);
        long t0 = 0L;

        for (int i = 0; i < 3; i++) limiter.tryAcquire("key", t0);
        assertFalse(limiter.tryAcquire("key", t0).allowed());

        // After 1s the bucket is fully drained
        long t1 = t0 + SEC;
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("key", t1).allowed());
        }
        assertFalse(limiter.tryAcquire("key", t1).allowed());
    }

    @Test
    void levelDoesNotGoBelowZero() {
        // Advance far beyond full drain — should still only allow up to capacity
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 1);
        long t0 = 0L;

        limiter.tryAcquire("key", t0); // level=1

        // Jump 100s ahead — level should be clamped to 0, not negative
        long t100 = t0 + 100 * SEC;
        assertTrue(limiter.tryAcquire("key", t100).allowed()); // level=1
        assertTrue(limiter.tryAcquire("key", t100).allowed()); // level=2
        assertFalse(limiter.tryAcquire("key", t100).allowed()); // full
    }

    // -------------------------------------------------------------------------
    // Denial when full — retryAfterNanos
    // -------------------------------------------------------------------------

    @Test
    void retryAfterIsApproximatelyOneDrainUnit() {
        // capacity=1, leak=1/s → once full, retry after ~1s
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(1, 1);
        long now = 0L;

        limiter.tryAcquire("key", now);
        RateDecision denied = limiter.tryAcquire("key", now);

        assertFalse(denied.allowed());
        long expected = SEC; // 1/leakPerNano = 1s
        assertTrue(Math.abs(denied.retryAfterNanos() - expected) < 1_000_000L,
                "retryAfter should be ~1s, got " + denied.retryAfterNanos());
    }

    // -------------------------------------------------------------------------
    // Independent keys
    // -------------------------------------------------------------------------

    @Test
    void keysAreIndependent() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(1, 1);
        long now = 0L;

        assertTrue(limiter.tryAcquire("A", now).allowed());
        assertTrue(limiter.tryAcquire("B", now).allowed());

        assertFalse(limiter.tryAcquire("A", now).allowed());
        assertFalse(limiter.tryAcquire("B", now).allowed());
    }

    @Test
    void exhaustingOneKeyDoesNotAffectAnother() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("A", now);
        limiter.tryAcquire("A", now);
        assertFalse(limiter.tryAcquire("A", now).allowed());

        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertFalse(limiter.tryAcquire("B", now).allowed());
    }

    // -------------------------------------------------------------------------
    // Stats
    // -------------------------------------------------------------------------

    @Test
    void statsReflectActivity() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // denied
        limiter.tryAcquire("b", now); // allowed

        LimiterStats s = limiter.stats();
        assertEquals("leaky_bucket", s.algorithm());
        assertEquals(4, s.totalRequests());
        assertEquals(3, s.allowedRequests());
        assertEquals(1, s.deniedRequests());
        assertEquals(2, s.activeKeys());
    }

    // -------------------------------------------------------------------------
    // Constructor validation
    // -------------------------------------------------------------------------

    @Test
    void constructorRejectsZeroCapacity() {
        assertThrows(IllegalArgumentException.class,
                () -> new LeakyBucketRateLimiter(0, 1));
    }

    @Test
    void constructorRejectsZeroLeakRate() {
        assertThrows(IllegalArgumentException.class,
                () -> new LeakyBucketRateLimiter(5, 0));
    }

    // -------------------------------------------------------------------------
    // forRule factory
    // -------------------------------------------------------------------------

    @Test
    void forRule_createsLimiterWithWindowSemantics() {
        // capacity=5, window=5s → drains completely in 5 seconds
        LeakyBucketRateLimiter limiter = LeakyBucketRateLimiter.forRule(5, 5);

        // Fill bucket
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("key", 0L).allowed());
        }
        assertFalse(limiter.tryAcquire("key", 0L).allowed(), "bucket must be full");

        // After full drain period, bucket empties again
        assertTrue(limiter.tryAcquire("key", 5 * SEC).allowed(),
                "bucket must drain after one window");
    }

    @Test
    void forRule_rejectsNonPositiveLimitRequests() {
        assertThrows(IllegalArgumentException.class, () -> LeakyBucketRateLimiter.forRule(0, 10));
        assertThrows(IllegalArgumentException.class, () -> LeakyBucketRateLimiter.forRule(-1, 10));
    }

    @Test
    void forRule_rejectsNonPositiveWindowSeconds() {
        assertThrows(IllegalArgumentException.class, () -> LeakyBucketRateLimiter.forRule(10, 0));
        assertThrows(IllegalArgumentException.class, () -> LeakyBucketRateLimiter.forRule(10, -1));
    }

    // -------------------------------------------------------------------------
    // tryAcquireMulti
    // -------------------------------------------------------------------------

    @Test
    void tryAcquireMulti_withinCapacity_isAllowed() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(10, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 4);
        assertTrue(d.allowed());
        assertEquals(6, d.remainingTokens(), "remaining = capacity(10) - level(4)");
    }

    @Test
    void tryAcquireMulti_exceedsCapacity_isDenied() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(3, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 5);
        assertFalse(d.allowed());
        assertTrue(d.retryAfterNanos() > 0, "retry hint must indicate wait time");
    }

    @Test
    void tryAcquireMulti_exactlyAtCapacity_isAllowed() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(5, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 5);
        assertTrue(d.allowed());
        assertEquals(0, d.remainingTokens());
    }

    // -------------------------------------------------------------------------
    // peekAcquire
    // -------------------------------------------------------------------------

    @Test
    void peekAcquire_doesNotDrainOrFillBucket() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(5, 1);

        RateDecision peek = limiter.peekAcquire("key", 0L, 3);
        assertTrue(peek.allowed());
        assertEquals(2, peek.remainingTokens(), "remaining = capacity(5) - peeked(3)");

        // Real acquire must still see full capacity (peek is non-mutating)
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("key", 0L).allowed(),
                    "peek must not fill the bucket");
        }
        assertFalse(limiter.tryAcquire("key", 0L).allowed());
    }

    @Test
    void peekAcquire_denied_whenBucketFull() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 1);
        // Fill the bucket
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        RateDecision peek = limiter.peekAcquire("key", 0L, 1);
        assertFalse(peek.allowed(), "full bucket must deny peek");
        assertTrue(peek.retryAfterNanos() > 0);
    }

    @Test
    void peekAcquire_accountsForElapsedDrain() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 2); // drains 2/s
        // Fill bucket
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);
        assertFalse(limiter.peekAcquire("key", 0L, 1).allowed(), "full at t=0");

        // After 1s bucket drained → peek should see room
        assertTrue(limiter.peekAcquire("key", SEC, 2).allowed(), "drained at t=1s");
    }

    // -------------------------------------------------------------------------
    // evictExpired
    // -------------------------------------------------------------------------

    @Test
    void evictExpired_removesDrainedBuckets() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(2, 2); // drains fully in 1s
        limiter.tryAcquire("key", 0L); // level=1

        assertEquals(1, limiter.stats().activeKeys());

        // After 2 seconds level is 0 → evictable
        limiter.evictExpired(2 * SEC);

        assertEquals(0, limiter.stats().activeKeys(),
                "fully-drained bucket must be evicted");
    }

    @Test
    void evictExpired_doesNotEvictActiveBuckets() {
        LeakyBucketRateLimiter limiter = new LeakyBucketRateLimiter(10, 1);
        limiter.tryAcquire("key", 0L); // level=1

        // Evict at t=0 — level is 1, not yet drained
        limiter.evictExpired(0L);

        assertEquals(1, limiter.stats().activeKeys(),
                "bucket with non-zero level must not be evicted");
    }
}
