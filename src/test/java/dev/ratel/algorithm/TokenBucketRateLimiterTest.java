package dev.ratel.algorithm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TokenBucketRateLimiterTest {

    private static final long SEC = 1_000_000_000L; // 1 second in nanos

    // -------------------------------------------------------------------------
    // allows within capacity
    // -------------------------------------------------------------------------

    @Test
    void allowsAllRequestsWithinCapacity() {
        // capacity=5, refill=1/s — bucket starts full
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1);
        long now = 0L;

        for (int i = 4; i >= 0; i--) {
            RateDecision d = limiter.tryAcquire("user:1", now);
            assertTrue(d.allowed(), "request " + (5 - i) + " should be allowed");
            assertEquals(i, d.remainingTokens());
            assertEquals("token_bucket", d.algorithm());
        }
    }

    // -------------------------------------------------------------------------
    // denies after exhaustion
    // -------------------------------------------------------------------------

    @Test
    void deniesWhenBucketExhausted() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        long now = 0L;

        assertTrue(limiter.tryAcquire("user:1", now).allowed());
        assertTrue(limiter.tryAcquire("user:1", now).allowed());

        RateDecision denied = limiter.tryAcquire("user:1", now);
        assertFalse(denied.allowed());
        assertEquals(0L, denied.remainingTokens());
        assertTrue(denied.retryAfterNanos() > 0, "should indicate non-zero wait");
    }

    @Test
    void retryAfterIsApproximatelyOneFullRefillCycle() {
        // capacity=1, refill=1/s → after exhaustion, need to wait ~1 second
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1);
        long now = 0L;

        limiter.tryAcquire("key", now); // consume the single token
        RateDecision denied = limiter.tryAcquire("key", now);

        assertFalse(denied.allowed());
        // Should be ~1 second (within 1 ms tolerance for floating-point)
        long oneSec = 1_000_000_000L;
        assertTrue(Math.abs(denied.retryAfterNanos() - oneSec) < 1_000_000L,
                "retryAfter should be ~1s, got " + denied.retryAfterNanos());
    }

    // -------------------------------------------------------------------------
    // refills over time
    // -------------------------------------------------------------------------

    @Test
    void refillsAfterElapsedTime() {
        // capacity=3, refill=3/s → full refill in 1 second
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(3, 3);
        long t0 = 0L;

        // drain bucket completely
        limiter.tryAcquire("key", t0);
        limiter.tryAcquire("key", t0);
        limiter.tryAcquire("key", t0);
        assertFalse(limiter.tryAcquire("key", t0).allowed(), "should be empty");

        // advance 1 second — should refill to full capacity (3 tokens)
        long t1 = t0 + SEC;
        RateDecision d = limiter.tryAcquire("key", t1);
        assertTrue(d.allowed());
        assertEquals(2, d.remainingTokens()); // 3 refilled, 1 consumed → 2 left
    }

    @Test
    void partialRefillAllowsSomeRequests() {
        // capacity=4, refill=2/s → 0.5s gives 1 token
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(4, 2);
        long t0 = 0L;

        // drain all 4 tokens
        for (int i = 0; i < 4; i++) limiter.tryAcquire("key", t0);
        assertFalse(limiter.tryAcquire("key", t0).allowed());

        // advance 0.5s → 1 token refilled
        long t1 = t0 + SEC / 2;
        assertTrue(limiter.tryAcquire("key", t1).allowed());
        assertFalse(limiter.tryAcquire("key", t1).allowed()); // 2nd should still fail
    }

    @Test
    void tokensDoNotExceedCapacity() {
        // capacity=2, advance by 10 full seconds — should not accumulate more than 2
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        long t0 = 0L;

        // consume both tokens
        limiter.tryAcquire("key", t0);
        limiter.tryAcquire("key", t0);

        // advance way past full refill
        long t1 = t0 + 10 * SEC;
        RateDecision d = limiter.tryAcquire("key", t1);
        assertTrue(d.allowed());
        assertEquals(1, d.remainingTokens()); // capped at 2, consumed 1 → 1 left
    }

    // -------------------------------------------------------------------------
    // independent keys
    // -------------------------------------------------------------------------

    @Test
    void keysAreIndependent() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1);
        long now = 0L;

        RateDecision a = limiter.tryAcquire("user:A", now);
        RateDecision b = limiter.tryAcquire("user:B", now);

        assertTrue(a.allowed(), "user:A should be allowed");
        assertTrue(b.allowed(), "user:B should be allowed — independent bucket");
    }

    @Test
    void exhaustingOneKeyDoesNotAffectAnother() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        long now = 0L;

        // drain user:A
        limiter.tryAcquire("user:A", now);
        limiter.tryAcquire("user:A", now);
        assertFalse(limiter.tryAcquire("user:A", now).allowed());

        // user:B is unaffected
        assertTrue(limiter.tryAcquire("user:B", now).allowed());
        assertTrue(limiter.tryAcquire("user:B", now).allowed());
        assertFalse(limiter.tryAcquire("user:B", now).allowed());
    }

    // -------------------------------------------------------------------------
    // stats
    // -------------------------------------------------------------------------

    @Test
    void statsReflectActivity() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // denied

        LimiterStats s = limiter.stats();
        assertEquals("token_bucket", s.algorithm());
        assertEquals(3, s.totalRequests());
        assertEquals(2, s.allowedRequests());
        assertEquals(1, s.deniedRequests());
        assertEquals(1, s.activeKeys());
    }

    // -------------------------------------------------------------------------
    // constructor validation
    // -------------------------------------------------------------------------

    @Test
    void constructorRejectsZeroCapacity() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBucketRateLimiter(0, 1));
    }

    @Test
    void constructorRejectsZeroRefillRate() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenBucketRateLimiter(10, 0));
    }

    // -------------------------------------------------------------------------
    // forRule factory
    // -------------------------------------------------------------------------

    @Test
    void forRule_createsLimiterWithWindowSemantics() {
        // capacity=10, window=10s → full refill over exactly one window
        TokenBucketRateLimiter limiter = TokenBucketRateLimiter.forRule(10, 10);

        // Drain all 10 tokens at the same instant (no refill between calls)
        long t0 = 0L;
        for (int i = 0; i < 10; i++) {
            assertTrue(limiter.tryAcquire("key", t0).allowed(),
                    "request " + i + " should be allowed — bucket not yet empty");
        }
        assertFalse(limiter.tryAcquire("key", t0).allowed(),
                "bucket must be empty after all capacity consumed at t=0");

        // After one full window the bucket refills to capacity
        assertTrue(limiter.tryAcquire("key", t0 + 10 * SEC).allowed(),
                "bucket must be full again after one window");
    }

    @Test
    void forRule_rejectsNonPositiveLimitRequests() {
        assertThrows(IllegalArgumentException.class, () -> TokenBucketRateLimiter.forRule(0, 10));
        assertThrows(IllegalArgumentException.class, () -> TokenBucketRateLimiter.forRule(-1, 10));
    }

    @Test
    void forRule_rejectsNonPositiveWindowSeconds() {
        assertThrows(IllegalArgumentException.class, () -> TokenBucketRateLimiter.forRule(10, 0));
        assertThrows(IllegalArgumentException.class, () -> TokenBucketRateLimiter.forRule(10, -1));
    }

    // -------------------------------------------------------------------------
    // tryAcquireMulti
    // -------------------------------------------------------------------------

    @Test
    void tryAcquireMulti_withinCapacity_isAllowed() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 3);
        assertTrue(d.allowed());
        assertEquals(7, d.remainingTokens(), "remaining = capacity(10) - tokens(3)");
    }

    @Test
    void tryAcquireMulti_exceedsCapacity_isDenied() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 5);
        assertFalse(d.allowed());
        assertTrue(d.retryAfterNanos() > 0);
    }

    @Test
    void tryAcquireMulti_exactlyAtCapacity_isAllowed() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 5);
        assertTrue(d.allowed());
        assertEquals(0, d.remainingTokens());
    }

    // -------------------------------------------------------------------------
    // peekAcquire
    // -------------------------------------------------------------------------

    @Test
    void peekAcquire_doesNotConsumeTokens() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1);
        // Peek 3 tokens — should not mutate state
        RateDecision peek = limiter.peekAcquire("key", 0L, 3);
        assertTrue(peek.allowed());
        assertEquals(2, peek.remainingTokens(), "remaining after peeking 3 from 5");

        // Full capacity should still be available after peek
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("key", 0L).allowed(),
                    "peek must not consume tokens");
        }
        assertFalse(limiter.tryAcquire("key", 0L).allowed());
    }

    @Test
    void peekAcquire_denied_whenInsufficientTokens() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1);
        // Drain bucket first
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        RateDecision peek = limiter.peekAcquire("key", 0L, 1);
        assertFalse(peek.allowed());
        assertTrue(peek.retryAfterNanos() > 0);
    }

    @Test
    void peekAcquire_accountsForElapsedRefill() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 5); // 5 tokens/s
        // Drain all 5 tokens
        for (int i = 0; i < 5; i++) limiter.tryAcquire("key", 0L);
        assertFalse(limiter.peekAcquire("key", 0L, 1).allowed(), "empty at t=0");

        // After 1 second, 5 tokens refilled → peek should show available
        assertTrue(limiter.peekAcquire("key", SEC, 3).allowed(), "refilled at t=1s");
    }

    // -------------------------------------------------------------------------
    // evictExpired
    // -------------------------------------------------------------------------

    @Test
    void evictExpired_removesFullyRefilled_idleKeys() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 2); // 2 tokens/s
        // Create a bucket for "key" at t=0 and drain it
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        LimiterStats before = limiter.stats();
        assertEquals(1, before.activeKeys());

        // Advance past full refill cycle (capacity=2, rate=2/s → full in 1 s)
        // With elapsed > fullRefillNanos, bucket projected to be full → evictable
        limiter.evictExpired(2 * SEC); // 2 seconds later

        LimiterStats after = limiter.stats();
        assertEquals(0, after.activeKeys(), "idle fully-refilled bucket should be evicted");
    }

    @Test
    void evictExpired_doesNotEvictRecentlyActiveKeys() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 1);
        limiter.tryAcquire("key", 0L); // partially drain

        // Evict at t=0 — not enough time has elapsed for a full refill
        limiter.evictExpired(0L);

        assertEquals(1, limiter.stats().activeKeys(),
                "active bucket must not be evicted prematurely");
    }

    /**
     * A bucket at full capacity ({@code projected >= capacity}) must NOT be evicted when it
     * was accessed too recently ({@code elapsed < fullRefillNanos}) — only the second
     * sub-expression of the {@code &&} predicate is false.
     *
     * <p>Setup: drain at t=0, then call {@code tryAcquireMulti} with 0 tokens at t=2*SEC to
     * trigger a refill to capacity without consuming anything ({@code tokens = capacity = 1},
     * {@code lastRefillNanos = 2*SEC}).  Immediately evicting at t=2*SEC gives
     * {@code elapsed = 0 < fullRefillNanos = 1*SEC} → predicate is false.
     */
    @Test
    void evictExpired_doesNotEvict_fullBucketIdledLessThanFullRefillCycle() {
        // capacity=1, rate=1tok/s → fullRefillNanos=1*SEC
        // After tryAcquireMulti with 0 tokens at t=2*SEC, bucket is full (tokens=1=capacity),
        // lastRefillNanos=2*SEC. evictExpired(2*SEC) → elapsed=0 < fullRefillNanos → don't evict.
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 1);
        limiter.tryAcquire("key", 0L);  // tokens=0, lastRefillNanos=0

        // Advance 2s; tryAcquireMulti with 0 tokens refills but does not consume
        limiter.tryAcquireMulti("key", 2 * SEC, 0); // tokens=min(1,0+2)=1=capacity, consume 0

        // evictExpired immediately at the same instant — elapsed=0 < fullRefillNanos=1*SEC
        // projected = min(1, 1 + 0) = 1 = capacity → first condition true,
        // but elapsed=0 < fullRefillNanos=1*SEC → second condition false → do not evict
        limiter.evictExpired(2 * SEC);

        assertEquals(1, limiter.stats().activeKeys(),
                "full bucket must not be evicted before the idle period has elapsed");
    }
}
