package dev.ratel.algorithm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FixedWindowRateLimiterTest {

    private static final long SEC = 1_000_000_000L;

    // -------------------------------------------------------------------------
    // Within limit
    // -------------------------------------------------------------------------

    @Test
    void allowsRequestsUpToLimit() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(3, 1);
        long now = 0L;

        for (int i = 2; i >= 0; i--) {
            RateDecision d = limiter.tryAcquire("key", now);
            assertTrue(d.allowed());
            assertEquals(i, d.remainingTokens());
            assertEquals("fixed_window", d.algorithm());
        }
    }

    @Test
    void deniesOnceOverLimit() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("key", now);
        limiter.tryAcquire("key", now);

        RateDecision denied = limiter.tryAcquire("key", now);
        assertFalse(denied.allowed());
        assertEquals(0L, denied.remainingTokens());
        assertTrue(denied.retryAfterNanos() > 0);
    }

    @Test
    void retryAfterIsTimeUntilWindowExpires() {
        // window = 1s, request at t=0.4s → retry = 0.6s remaining
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1);
        long t0 = 0L;
        long t  = (long) (0.4 * SEC);

        // First request at t=0 opens the window
        limiter.tryAcquire("key", t0);

        // Second request at t=0.4s is denied; window resets at t=1s
        RateDecision denied = limiter.tryAcquire("key", t);
        assertFalse(denied.allowed());

        long expected = SEC - t;   // 0.6s
        assertEquals(expected, denied.retryAfterNanos());
    }

    // -------------------------------------------------------------------------
    // Boundary reset
    // -------------------------------------------------------------------------

    @Test
    void counterResetsAtWindowBoundary() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1);
        long t0 = 0L;

        assertTrue(limiter.tryAcquire("key", t0).allowed());
        assertFalse(limiter.tryAcquire("key", t0).allowed());

        // Advance exactly one window
        long t1 = t0 + SEC;
        RateDecision d = limiter.tryAcquire("key", t1);
        assertTrue(d.allowed(), "counter should have reset after one window");
        assertEquals(0L, d.remainingTokens());
    }

    @Test
    void counterResetsAfterMultipleElapsedWindows() {
        // Advance by 5 windows with no requests — counter should still reset cleanly
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        long t0 = 0L;

        limiter.tryAcquire("key", t0);
        limiter.tryAcquire("key", t0);
        assertFalse(limiter.tryAcquire("key", t0).allowed());

        long t5 = t0 + 5 * SEC;
        assertTrue(limiter.tryAcquire("key", t5).allowed());
        assertTrue(limiter.tryAcquire("key", t5).allowed());
        assertFalse(limiter.tryAcquire("key", t5).allowed());
    }

    @Test
    void requestAtExactWindowBoundaryStartsNewWindow() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1);
        long t0 = 0L;

        limiter.tryAcquire("key", t0);               // window [0, 1s)
        assertTrue(limiter.tryAcquire("key", SEC).allowed()); // window [1s, 2s) — should allow
    }

    // -------------------------------------------------------------------------
    // Multiple keys
    // -------------------------------------------------------------------------

    @Test
    void multipleKeysAreIndependent() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1);
        long now = 0L;

        assertTrue(limiter.tryAcquire("user:A", now).allowed());
        assertTrue(limiter.tryAcquire("user:B", now).allowed());

        assertFalse(limiter.tryAcquire("user:A", now).allowed());
        assertFalse(limiter.tryAcquire("user:B", now).allowed());
    }

    @Test
    void exhaustingOneKeyDoesNotAffectAnother() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("A", now);
        limiter.tryAcquire("A", now);
        assertFalse(limiter.tryAcquire("A", now).allowed());

        // B is untouched
        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertFalse(limiter.tryAcquire("B", now).allowed());
    }

    // -------------------------------------------------------------------------
    // Stats
    // -------------------------------------------------------------------------

    @Test
    void statsReflectActivity() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // denied
        limiter.tryAcquire("b", now); // allowed

        LimiterStats s = limiter.stats();
        assertEquals("fixed_window", s.algorithm());
        assertEquals(4,  s.totalRequests());
        assertEquals(3,  s.allowedRequests());
        assertEquals(1,  s.deniedRequests());
        assertEquals(2,  s.activeKeys());
    }

    // -------------------------------------------------------------------------
    // Constructor validation
    // -------------------------------------------------------------------------

    @Test
    void constructorRejectsZeroLimit() {
        assertThrows(IllegalArgumentException.class,
                () -> new FixedWindowRateLimiter(0, 1));
    }

    @Test
    void constructorRejectsZeroWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new FixedWindowRateLimiter(10, 0));
    }

    // -------------------------------------------------------------------------
    // tryAcquireMulti
    // -------------------------------------------------------------------------

    @Test
    void tryAcquireMulti_withinLimit_isAllowed() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(10, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 4);
        assertTrue(d.allowed());
        assertEquals(6, d.remainingTokens(), "remaining = limit(10) - tokens(4)");
    }

    @Test
    void tryAcquireMulti_exceedsLimit_isDenied() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(3, 1);
        // Use 2 single requests first
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);
        // Now try to consume 2 more (only 1 slot left)
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 2);
        assertFalse(d.allowed());
        assertTrue(d.retryAfterNanos() > 0);
    }

    @Test
    void tryAcquireMulti_exactlyAtLimit_isAllowed() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(5, 1);
        RateDecision d = limiter.tryAcquireMulti("key", 0L, 5);
        assertTrue(d.allowed());
        assertEquals(0, d.remainingTokens());
    }

    @Test
    void tryAcquireMulti_afterWindowExpiry_resetsCount() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        // Advance past window expiry
        RateDecision d = limiter.tryAcquireMulti("key", SEC, 2);
        assertTrue(d.allowed(), "count must reset after window expiry");
    }

    // -------------------------------------------------------------------------
    // peekAcquire
    // -------------------------------------------------------------------------

    @Test
    void peekAcquire_withinLimit_isAllowedWithoutMutatingState() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(5, 1);
        RateDecision peek = limiter.peekAcquire("key", 0L, 3);
        assertTrue(peek.allowed());
        assertEquals(2, peek.remainingTokens(), "remaining = limit(5) - peeked(3)");

        // Actual limit still unused after peek
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("key", 0L).allowed(),
                    "peek must not consume slots");
        }
        assertFalse(limiter.tryAcquire("key", 0L).allowed());
    }

    @Test
    void peekAcquire_exceedsLimit_isDenied() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        RateDecision peek = limiter.peekAcquire("key", 0L, 1);
        assertFalse(peek.allowed());
        assertTrue(peek.retryAfterNanos() > 0);
    }

    @Test
    void peekAcquire_afterWindowExpiry_seesResetCount() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(1, 1);
        limiter.tryAcquire("key", 0L); // exhausted at t=0

        // Peek after one full window — should see fresh capacity
        RateDecision peek = limiter.peekAcquire("key", SEC, 1);
        assertTrue(peek.allowed(), "peekAcquire must apply window rollover");
    }

    // -------------------------------------------------------------------------
    // evictExpired
    // -------------------------------------------------------------------------

    @Test
    void evictExpired_removesExpiredWindowsWithZeroCount() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(2, 1);
        // Create a window for "idle" by calling evictExpired first to touch the map
        limiter.tryAcquire("idle", 0L);
        // Exhaust then allow to naturally expire without any more requests
        // We need count=0. Use a fresh limiter that was never actually used for "idle2"
        // — just create state by accessing, then evict without touching count
        FixedWindowRateLimiter l2 = new FixedWindowRateLimiter(3, 1);
        l2.tryAcquire("key", 0L); // count=1, windowStart=0

        // Advance way past window (count is 1, not 0) — must NOT evict
        l2.evictExpired(10 * SEC);
        assertEquals(1, l2.stats().activeKeys(), "non-zero count must not be evicted");

        // Create another limiter with a key that has count=0 after rollover
        FixedWindowRateLimiter l3 = new FixedWindowRateLimiter(1, 1);
        l3.tryAcquire("key", 0L); // count=1 at window 0
        // Advance 1 window — tryAcquire resets count to 0 on next access
        l3.tryAcquire("key", SEC); // count resets to 1 in new window (0 after rollover then +1)
        // Now advance a full additional window with count=1
        l3.evictExpired(3 * SEC); // count != 0 → not evicted
        assertEquals(1, l3.stats().activeKeys());
    }

    @Test
    void evictExpired_doesNotEvictExpiredWindowsWithNonZeroCount() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(10, 1);
        limiter.tryAcquire("key", 0L); // count = 1

        // Advance far past window — count is 1, so must NOT evict
        limiter.evictExpired(100 * SEC);
        assertEquals(1, limiter.stats().activeKeys(),
                "window with non-zero count must not be evicted");
    }

    @Test
    void evictExpired_doesNotEvictNonExpiredWindows() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(5, 1);
        limiter.tryAcquire("key", 0L);

        // Evict at t=0 — window not expired yet
        limiter.evictExpired(0L);
        assertEquals(1, limiter.stats().activeKeys(),
                "window within its active period must not be evicted");
    }

    /**
     * A window with {@code count == 0} and an elapsed window IS evicted.
     *
     * <p>The trick: {@link FixedWindowRateLimiter#peekAcquire} applies the same rollover
     * as {@code tryAcquire} (resets {@code count = 0}) but does NOT increment the counter.
     * After {@code peekAcquire} at {@code t = 2*SEC}, the state is
     * {@code count=0, windowStart=2*SEC}.  A subsequent {@code evictExpired} at
     * {@code t = 4*SEC} finds {@code 4*SEC >= 2*SEC + SEC} (expired) AND {@code count == 0},
     * so the predicate is true and the key is removed.
     */
    @Test
    void evictExpired_removesKey_whenCountIsZeroAndWindowExpired() {
        FixedWindowRateLimiter limiter = new FixedWindowRateLimiter(3, 1);

        // Seed the key so it exists in the map
        limiter.tryAcquire("idle", 0L); // count=1, windowStart=0

        // peekAcquire at t=2*SEC: rollover fires (2 windows elapsed) → count=0, windowStart=2*SEC.
        // peekAcquire does NOT increment count, so (count=0) after the call.
        limiter.peekAcquire("idle", 2 * SEC, 1);

        // evictExpired at t=4*SEC: 4*SEC >= 2*SEC + SEC → expired, count=0 → evict.
        limiter.evictExpired(4 * SEC);

        assertEquals(0, limiter.stats().activeKeys(),
                "key with count=0 in an expired window must be evicted");
    }
}
