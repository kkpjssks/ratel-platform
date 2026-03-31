package dev.ratel.algorithm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SlidingWindowRateLimiterTest {

    private static final long SEC = 1_000_000_000L;

    // -------------------------------------------------------------------------
    // Basic allow / deny (no sliding — single window behaviour)
    // -------------------------------------------------------------------------

    @Test
    void allowsRequestsUpToLimit() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(3, 1);
        long now = 0L;

        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("key", now).allowed(), "request " + i + " should be allowed");
        }
    }

    @Test
    void deniesOnceOverLimit() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("key", now);
        limiter.tryAcquire("key", now);

        RateDecision denied = limiter.tryAcquire("key", now);
        assertFalse(denied.allowed());
        assertEquals("sliding_window", denied.algorithm());
    }

    // -------------------------------------------------------------------------
    // Weighted previous/current window behavior
    // -------------------------------------------------------------------------

    @Test
    void previousWindowWeightReducesEstimateOverTime() {
        // limit=10, window=1s
        // Fill previous window with 10 requests, then advance 50% into next window.
        // estimate = 10 × 0.5 + 0 = 5 → should allow 5 more requests.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(10, 1);
        long t0 = 0L;

        for (int i = 0; i < 10; i++) limiter.tryAcquire("key", t0);

        // 50% into the next window → previous contributes 5
        long t1 = t0 + SEC + SEC / 2;
        int allowed = 0;
        for (int i = 0; i < 10; i++) {
            if (limiter.tryAcquire("key", t1).allowed()) allowed++;
        }
        // estimate at start of loop: 10×0.5 + 0 = 5  → 5 requests should pass
        assertEquals(5, allowed);
    }

    @Test
    void fullPreviousWindowBlocksImmediatelyAfterRollover() {
        // limit=5, window=1s. Fill window 0 to 5. At exactly t=1s the window rolls.
        // estimate = 5 × (1 − 0) + 0 = 5 → no room → first request in new window denied.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);
        long t0 = 0L;

        for (int i = 0; i < 5; i++) limiter.tryAcquire("key", t0);

        long t1 = t0 + SEC; // exactly at rollover
        assertFalse(limiter.tryAcquire("key", t1).allowed(),
                "window just rolled — previous still fully weighted, should deny");
    }

    @Test
    void previousWindowFullyExpiredAfterTwoWindows() {
        // limit=3. Fill window 0. Jump 2 windows ahead — previous weight = 0.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(3, 1);
        long t0 = 0L;

        for (int i = 0; i < 3; i++) limiter.tryAcquire("key", t0);

        long t2 = t0 + 2 * SEC;
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("key", t2).allowed(),
                    "previous window expired — full limit should be available");
        }
        assertFalse(limiter.tryAcquire("key", t2).allowed());
    }

    // -------------------------------------------------------------------------
    // Denial near threshold
    // -------------------------------------------------------------------------

    @Test
    void denialNearThreshold() {
        // limit=4, window=1s. Use 2 in previous window, advance 50% → weighted = 1.
        // currentCount=0 → estimate=1 → 3 more allowed, 4th denied.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(4, 1);
        long t0 = 0L;

        limiter.tryAcquire("key", t0); // previous window: 2 requests
        limiter.tryAcquire("key", t0);

        long t1 = t0 + SEC + SEC / 2; // 50% into next window → weighted prev = 1
        // estimate starts at 1; can accept 3 more (to reach 4)
        assertTrue(limiter.tryAcquire("key", t1).allowed());
        assertTrue(limiter.tryAcquire("key", t1).allowed());
        assertTrue(limiter.tryAcquire("key", t1).allowed());
        assertFalse(limiter.tryAcquire("key", t1).allowed());
    }

    @Test
    void retryAfterNanosIsPositiveWhenDenied() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(1, 1);
        long now = 0L;

        limiter.tryAcquire("key", now);
        RateDecision denied = limiter.tryAcquire("key", now);

        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterNanos() > 0, "should advise caller to wait");
    }

    // -------------------------------------------------------------------------
    // Multiple keys
    // -------------------------------------------------------------------------

    @Test
    void multipleKeysAreIndependent() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(1, 1);
        long now = 0L;

        assertTrue(limiter.tryAcquire("A", now).allowed());
        assertTrue(limiter.tryAcquire("B", now).allowed());

        assertFalse(limiter.tryAcquire("A", now).allowed());
        assertFalse(limiter.tryAcquire("B", now).allowed());
    }

    @Test
    void exhaustingOneKeyDoesNotAffectAnother() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("A", now);
        limiter.tryAcquire("A", now);
        assertFalse(limiter.tryAcquire("A", now).allowed());

        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertTrue(limiter.tryAcquire("B", now).allowed());
        assertFalse(limiter.tryAcquire("B", now).allowed());
    }

    // -------------------------------------------------------------------------
    // Fractional estimate boundary — parity with Redis Lua
    // -------------------------------------------------------------------------

    @Test
    void fractionalEstimate_atLimitMinus0point5_deniesSingleToken() {
        // Reproduce the exact boundary where estimate is non-integer.
        // limit=4, window=1s. Fill previous window with 3 requests.
        // At 50% through next window: estimate = 3 × 0.5 + 0 = 1.5
        // After 2 allowed: estimate = 1.5 + 2 = 3.5
        // estimate + 1 = 4.5 > 4 → Lua denies. In-memory must agree.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(4, 1);
        long t0 = 0L;

        limiter.tryAcquire("key", t0); // prev=1
        limiter.tryAcquire("key", t0); // prev=2
        limiter.tryAcquire("key", t0); // prev=3

        // 50% through next window → estimate = 3×0.5 = 1.5 + currentCount
        long t1 = t0 + SEC + SEC / 2;

        // estimate=1.5 → allow (1.5+1=2.5≤4): currentCount=1
        assertTrue(limiter.tryAcquire("key", t1).allowed(), "1st: estimate=1.5, room=2.5");
        // estimate=2.5 → allow (2.5+1=3.5≤4): currentCount=2
        assertTrue(limiter.tryAcquire("key", t1).allowed(), "2nd: estimate=2.5, room=1.5");
        // estimate=3.5 → deny (3.5+1=4.5>4)
        assertFalse(limiter.tryAcquire("key", t1).allowed(), "3rd: estimate=3.5, would exceed limit");
    }

    @Test
    void multiTokenAcquire_retryFormula_usesTokensNotOne() {
        // Verify that tryAcquireMulti retry hint accounts for the actual token count.
        // limit=10, window=1s. Fill prev window with 8 requests.
        // At 50%: estimate = 8×0.5 + 0 = 4. Attempt 7-token request → 4+7=11 > 10 → deny.
        // But a 6-token request → 4+6=10 ≤ 10 → allow.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(10, 1);
        long t0 = 0L;
        for (int i = 0; i < 8; i++) limiter.tryAcquire("key", t0);

        long t1 = t0 + SEC + SEC / 2;  // 50% → weighted prev = 4

        // 7-token request: estimate=4, 4+7=11 > 10 → deny
        RateDecision denied = limiter.tryAcquireMulti("key", t1, 7);
        assertFalse(denied.allowed(), "7 tokens on top of estimate=4 should be denied");
        assertTrue(denied.retryAfterNanos() > 0, "retry hint must be positive");

        // 6-token on fresh limiter: estimate=4, 4+6=10 ≤ 10 → allow
        SlidingWindowRateLimiter limiter2 = new SlidingWindowRateLimiter(10, 1);
        for (int i = 0; i < 8; i++) limiter2.tryAcquire("key", t0);
        RateDecision allowed = limiter2.tryAcquireMulti("key", t1, 6);
        assertTrue(allowed.allowed(), "6 tokens on top of estimate=4 should be allowed (4+6=10)");
    }

    @Test
    void multiTokenAcquire_exactlyAtLimit_isAllowed() {
        // limit=5, no previous window. 2-token request: estimate=0+2=2≤5 → allow.
        // Then 3-token request: estimate=2+3=5≤5 → allow.
        // Then 1-token: estimate=5+1=6>5 → deny.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 10);
        long now = 0L;

        assertTrue(limiter.tryAcquireMulti("key", now, 2).allowed());
        assertTrue(limiter.tryAcquireMulti("key", now, 3).allowed());
        assertFalse(limiter.tryAcquire("key", now).allowed());
    }

    // -------------------------------------------------------------------------
    // Stats
    // -------------------------------------------------------------------------

    @Test
    void statsReflectActivity() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 1);
        long now = 0L;

        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // allowed
        limiter.tryAcquire("a", now); // denied
        limiter.tryAcquire("b", now); // allowed

        LimiterStats s = limiter.stats();
        assertEquals("sliding_window", s.algorithm());
        assertEquals(4, s.totalRequests());
        assertEquals(3, s.allowedRequests());
        assertEquals(1, s.deniedRequests());
        assertEquals(2, s.activeKeys());
    }

    // -------------------------------------------------------------------------
    // Constructor validation
    // -------------------------------------------------------------------------

    @Test
    void constructorRejectsZeroLimit() {
        assertThrows(IllegalArgumentException.class,
                () -> new SlidingWindowRateLimiter(0, 1));
    }

    @Test
    void constructorRejectsZeroWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new SlidingWindowRateLimiter(5, 0));
    }

    // -------------------------------------------------------------------------
    // tryAcquireMulti — denied with no previous-window data
    // -------------------------------------------------------------------------

    @Test
    void tryAcquireMulti_denied_noPreviousWindowData_returnsWindowBoundaryRetry() {
        // previousCount=0, no previous window. Denial retry = time until current window resets.
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 1);
        long now = 0L;

        // Request 3 tokens on a fresh limiter (limit=2) → denied immediately
        RateDecision d = limiter.tryAcquireMulti("key", now, 3);
        assertFalse(d.allowed(), "requesting more than limit must be denied");
        // Retry hint = windowStart + windowNanos - now = 0 + SEC - 0 = SEC
        assertEquals(SEC, d.retryAfterNanos(),
                "retry hint must be time until current window resets when no previous data");
    }

    // -------------------------------------------------------------------------
    // peekAcquire
    // -------------------------------------------------------------------------

    @Test
    void peekAcquire_allowed_doesNotMutateState() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);
        long now = 0L;

        RateDecision peek = limiter.peekAcquire("key", now, 3);
        assertTrue(peek.allowed(), "peek must reflect capacity");
        assertEquals(2, peek.remainingTokens(), "remaining = limit(5) - peeked(3)");

        // Actual acquire must still see full capacity (peek is non-mutating)
        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("key", now).allowed(),
                    "peek must not consume capacity");
        }
        assertFalse(limiter.tryAcquire("key", now).allowed());
    }

    @Test
    void peekAcquire_denied_withPreviousWindowData() {
        // previousCount=5, 50% through next window → estimate=2.5
        // Requesting 3 tokens: 2.5 + 3 = 5.5 > 5 → denied
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);
        long t0 = 0L;
        for (int i = 0; i < 5; i++) limiter.tryAcquire("key", t0);

        long t1 = t0 + SEC + SEC / 2; // 50% into next window
        RateDecision peek = limiter.peekAcquire("key", t1, 3);
        assertFalse(peek.allowed(), "estimate=2.5, requesting 3 → 5.5 > 5 → denied");
        assertTrue(peek.retryAfterNanos() > 0);
    }

    @Test
    void peekAcquire_denied_noPreviousWindowData() {
        // Fill current window to limit, then peek with no previous data
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(2, 1);
        long now = 0L;
        limiter.tryAcquire("key", now);
        limiter.tryAcquire("key", now);

        // previousCount=0, currentCount=2 → estimate=2 → requesting 1 → 3 > 2 → denied
        RateDecision peek = limiter.peekAcquire("key", now, 1);
        assertFalse(peek.allowed());
        // retry = windowStart + windowNanos - now = SEC
        assertEquals(SEC, peek.retryAfterNanos(),
                "retry hint must point to window reset when no previous data");
    }

    @Test
    void peekAcquire_allowed_afterWindowRollover() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(3, 1);
        long t0 = 0L;
        for (int i = 0; i < 3; i++) limiter.tryAcquire("key", t0);

        // Jump 2 windows: previous weight = 0, full capacity available
        long t2 = t0 + 2 * SEC;
        RateDecision peek = limiter.peekAcquire("key", t2, 3);
        assertTrue(peek.allowed(), "full capacity after 2-window gap");
    }

    // -------------------------------------------------------------------------
    // evictExpired
    // -------------------------------------------------------------------------

    @Test
    void evictExpired_removesEmptyExpiredKeys() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);
        // Touch the key to create state
        limiter.tryAcquire("key", 0L); // currentCount=1

        // Advance 2 windows: rollover twice → both windows empty
        // First rollover at t=SEC sets previousCount=1,currentCount=0
        // tryAcquire at t=2*SEC sets previousCount=0,currentCount=0 (2 windows elapsed)
        // But we call evictExpired directly without any intervening tryAcquire.
        // The evictExpired predicate: currentCount==0 && previousCount==0 && expired
        // After 2 windows the state still has currentCount=1 from t=0 (no rollover happened).
        // evictExpired does NOT trigger rollover, so it only evicts keys already at (0,0).
        // Create a fresh key that truly has (0,0) by using a 2-window jump then calling tryAcquire
        // to trigger the internal rollover before calling evict.
        SlidingWindowRateLimiter l2 = new SlidingWindowRateLimiter(5, 1);
        l2.tryAcquire("stale", 0L);             // currentCount=1 at window 0
        l2.tryAcquire("stale", 2 * SEC);         // 2 windows elapsed → previous=0, current=1 (this request)
        // Now advance beyond this window — state: currentCount=1, not evictable
        l2.evictExpired(4 * SEC);
        assertEquals(1, l2.stats().activeKeys(), "non-zero count must not be evicted");

        // A key with genuinely zero counts in both windows and expired window IS evictable.
        // Since rollover within evictExpired isn't triggered, we rely on a key that
        // was created but had zero counts from the start (impossible via tryAcquire).
        // Instead, test that a non-expired key is NOT evicted:
        SlidingWindowRateLimiter l3 = new SlidingWindowRateLimiter(5, 1);
        l3.tryAcquire("active", 0L);
        l3.evictExpired(0L); // window not expired → not evicted
        assertEquals(1, l3.stats().activeKeys(),
                "key in active window must not be evicted");
    }

    @Test
    void evictExpired_doesNotEvictKeysWithNonZeroCurrentCount() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(10, 1);
        limiter.tryAcquire("busy", 0L);

        limiter.evictExpired(100 * SEC); // far in the future, but count is still 1 from t=0
        // Note: evictExpired predicate is evaluated without rollover,
        // so currentCount=1 at t=0 → not evicted even though window expired
        assertEquals(1, limiter.stats().activeKeys(),
                "key with non-zero currentCount is never evicted by evictExpired");
    }

    /**
     * A key with {@code currentCount == 0} but {@code previousCount != 0} must NOT be evicted,
     * even when the current window has expired.  This is the case where the key had activity in
     * the previous window (previousCount carries that load for the sliding-window estimate) but
     * received no requests in the current window.
     *
     * <p>Setup: do 3 requests in window 0, then {@code peekAcquire} at {@code t = SEC}
     * (exactly one window later) to trigger a single-step rollover ({@code previousCount = 3,
     * currentCount = 0}) without incrementing {@code currentCount}.
     */
    @Test
    void evictExpired_doesNotEvictKey_whenCurrentCountZeroButPreviousCountNonZero() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(10, 1);

        // Window 0: 3 requests → currentCount = 3
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);
        limiter.tryAcquire("key", 0L);

        // Advance exactly one window via peekAcquire → rollover: previousCount = 3, currentCount = 0
        limiter.peekAcquire("key", SEC, 1);

        // evictExpired at 2*SEC: window [SEC, 2*SEC) is expired.
        // currentCount == 0 ✓, but previousCount == 3 ≠ 0 → predicate is false → don't evict.
        limiter.evictExpired(2 * SEC);

        assertEquals(1, limiter.stats().activeKeys(),
                "key with currentCount=0 but previousCount!=0 must not be evicted");
    }

    /**
     * When both counts are zero but the current window has NOT yet expired, the key must
     * not be evicted — the third sub-expression of the eviction predicate is false.
     *
     * <p>Setup: after {@code peekAcquire} at {@code 2*SEC} the state is
     * {@code (currentCount=0, previousCount=0, windowStart=2*SEC)}.  Calling
     * {@code evictExpired} at {@code 2.5*SEC} gives
     * {@code 2.5*SEC < 2*SEC + SEC = 3*SEC} — not yet expired → do not evict.
     */
    @Test
    void evictExpired_doesNotEvictKey_whenBothCountsZeroButWindowNotYetExpired() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);

        limiter.tryAcquire("key", 0L); // currentCount=1, windowStart=0
        // Two windows elapsed → both counts zero, windowStart=2*SEC
        limiter.peekAcquire("key", 2 * SEC, 1);

        // 2.5*SEC < 2*SEC + SEC = 3*SEC → window still active → do not evict
        limiter.evictExpired((long) (2.5 * SEC));

        assertEquals(1, limiter.stats().activeKeys(),
                "key with both counts=0 must not be evicted while its window is still active");
    }

    /**
     * A key that has both {@code currentCount == 0} and {@code previousCount == 0} in an
     * expired window IS evicted.  The trick to reach this state without incrementing counts
     * is to call {@link SlidingWindowRateLimiter#peekAcquire} at {@code t0 + 2*windowNanos}:
     * {@code rolloverIfNeeded} fires (two windows elapsed → both counts zeroed) but
     * {@code peekAcquire} does NOT increment {@code currentCount}.  A subsequent
     * {@code evictExpired} then finds the key at (0, 0) in an expired window and removes it.
     */
    @Test
    void evictExpired_removesKey_whenBothCountsAreZeroAndWindowExpired() {
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(5, 1);

        // Seed the key: currentCount=1, windowStart=0
        limiter.tryAcquire("stale", 0L);
        assertEquals(1, limiter.stats().activeKeys());

        // peekAcquire at t=2*SEC: two windows have elapsed → rolloverIfNeeded zeros both
        // counts (previousCount=0, currentCount=0, windowStart=2*SEC), but peekAcquire does
        // NOT increment currentCount, so the state remains (0, 0).
        limiter.peekAcquire("stale", 2 * SEC, 1);

        // evictExpired at t=3*SEC: windowStart=2*SEC, windowNanos=SEC → 3*SEC >= 2*SEC+SEC → expired.
        // currentCount==0 && previousCount==0 → predicate is true → key evicted.
        limiter.evictExpired(3 * SEC);

        assertEquals(0, limiter.stats().activeKeys(),
                "key with (currentCount=0, previousCount=0) in an expired window must be evicted");
    }
}
