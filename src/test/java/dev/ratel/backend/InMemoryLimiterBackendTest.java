package dev.ratel.backend;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.util.FakeClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryLimiterBackendTest {

    FakeClock              clock   = new FakeClock();
    InMemoryLimiterBackend backend = new InMemoryLimiterBackend(clock);

    LimitingRule tokenBucketRule = new LimitingRule(
            "rule-tb", "tenant-a", AlgorithmType.TOKEN_BUCKET, 5, 60, FailurePolicy.FAIL_OPEN);
    LimitingRule fixedWindowRule = new LimitingRule(
            "rule-fw", "tenant-a", AlgorithmType.FIXED_WINDOW, 3, 60, FailurePolicy.FAIL_CLOSED);
    LimitingRule slidingRule = new LimitingRule(
            "rule-sw", "tenant-a", AlgorithmType.SLIDING_WINDOW, 4, 60, FailurePolicy.FAIL_OPEN);
    LimitingRule leakyRule = new LimitingRule(
            "rule-lb", "tenant-a", AlgorithmType.LEAKY_BUCKET, 3, 60, FailurePolicy.FAIL_OPEN);

    @BeforeEach
    void init() {
        clock.setNanos(0);
    }

    // ── Allowed decisions ─────────────────────────────────────────────────────

    @Test
    void tokenBucket_allowsWithinLimit() {
        RateDecision d = backend.evaluate(tokenBucketRule, "key1", 1, false, "r1");

        assertTrue(d.allowed());
        assertEquals("memory", d.backend());
        assertEquals("rule-tb", d.ruleId());
        assertEquals("r1", d.requestId());
        assertTrue(d.remaining() >= 0);
    }

    @Test
    void fixedWindow_allowsWithinLimit() {
        for (int i = 0; i < 3; i++) {
            assertTrue(backend.evaluate(fixedWindowRule, "key2", 1, false, "r" + i).allowed());
        }
    }

    @Test
    void slidingWindow_allowsWithinLimit() {
        for (int i = 0; i < 4; i++) {
            assertTrue(backend.evaluate(slidingRule, "key3", 1, false, "r" + i).allowed());
        }
    }

    @Test
    void leakyBucket_allowsWithinLimit() {
        for (int i = 0; i < 3; i++) {
            assertTrue(backend.evaluate(leakyRule, "key4", 1, false, "r" + i).allowed());
        }
    }

    // ── Denied decisions ──────────────────────────────────────────────────────

    @Test
    void tokenBucket_deniesOverLimit() {
        for (int i = 0; i < 5; i++) {
            backend.evaluate(tokenBucketRule, "key5", 1, false, "r" + i);
        }
        RateDecision denied = backend.evaluate(tokenBucketRule, "key5", 1, false, "r6");

        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterMs() > 0);
    }

    @Test
    void fixedWindow_deniesOverLimit() {
        for (int i = 0; i < 3; i++) {
            backend.evaluate(fixedWindowRule, "key6", 1, false, "r" + i);
        }
        assertFalse(backend.evaluate(fixedWindowRule, "key6", 1, false, "r4").allowed());
    }

    // ── Multi-token (O(1) atomic acquire) ────────────────────────────────────

    @Test
    void multiToken_tokenBucket_consumesExactly() {
        // capacity=5, consume 3 at once → 2 remaining
        RateDecision d = backend.evaluate(tokenBucketRule, "mt-tb", 3, false, "r1");
        assertTrue(d.allowed());
        assertEquals(2, d.remaining());

        // consume 2 more → 0 remaining
        RateDecision d2 = backend.evaluate(tokenBucketRule, "mt-tb", 2, false, "r2");
        assertTrue(d2.allowed());
        assertEquals(0, d2.remaining());

        // next single token denied
        assertFalse(backend.evaluate(tokenBucketRule, "mt-tb", 1, false, "r3").allowed());
    }

    @Test
    void multiToken_fixedWindow_consumesExactly() {
        // limit=3, consume 2 at once → 1 remaining
        RateDecision d = backend.evaluate(fixedWindowRule, "mt-fw", 2, false, "r1");
        assertTrue(d.allowed());
        assertEquals(1, d.remaining());

        // consume 1 more → 0 remaining
        assertTrue(backend.evaluate(fixedWindowRule, "mt-fw", 1, false, "r2").allowed());

        // next token denied
        assertFalse(backend.evaluate(fixedWindowRule, "mt-fw", 1, false, "r3").allowed());
    }

    @Test
    void multiToken_deniedWhenRequestExceedsCapacity() {
        // capacity=5, attempt to consume 6 at once — must be denied atomically
        RateDecision d = backend.evaluate(tokenBucketRule, "mt-over", 6, false, "r1");
        assertFalse(d.allowed());
        assertTrue(d.retryAfterMs() > 0);

        // bucket must still be at full capacity (nothing was consumed)
        RateDecision recover = backend.evaluate(tokenBucketRule, "mt-over", 1, false, "r2");
        assertTrue(recover.allowed());
        assertEquals(4, recover.remaining());
    }

    @Test
    void multiToken_leakyBucket_consumesExactly() {
        // capacity=3, consume 2 at once → 0 remaining (ceiling(2)=2, capacity-2=1, but
        // remaining = capacity - ceil(level) = 3 - ceil(2.0) = 1)
        RateDecision d = backend.evaluate(leakyRule, "mt-lb", 2, false, "r1");
        assertTrue(d.allowed());

        // one more allowed
        assertTrue(backend.evaluate(leakyRule, "mt-lb", 1, false, "r2").allowed());

        // next denied (bucket full)
        assertFalse(backend.evaluate(leakyRule, "mt-lb", 1, false, "r3").allowed());
    }

    @Test
    void weightedTokens_consumesMultipleAtOnce() {
        // Limit=5, consume 5 in one call
        RateDecision d = backend.evaluate(tokenBucketRule, "key7", 5, false, "r1");
        assertTrue(d.allowed());

        // Next single token should be denied
        RateDecision next = backend.evaluate(tokenBucketRule, "key7", 1, false, "r2");
        assertFalse(next.allowed());
    }

    // ── Dry run ───────────────────────────────────────────────────────────────

    @Test
    void dryRun_doesNotConsumeTokens() {
        // Dry-run 10 times on a fresh bucket (capacity=5) — all must be allowed
        // because no state is mutated.
        for (int i = 0; i < 10; i++) {
            RateDecision d = backend.evaluate(tokenBucketRule, "dry-key", 1, true, "r" + i);
            assertTrue(d.allowed(), "dry-run must not consume tokens");
        }
        // A real call after dry-runs should still see full capacity
        RateDecision real = backend.evaluate(tokenBucketRule, "dry-key", 1, false, "real");
        assertTrue(real.allowed());
        assertEquals(4, real.remaining(), "full capacity must remain after dry-runs");
    }

    @Test
    void dryRun_reflectsActualState_whenBucketIsExhausted() {
        // Exhaust the bucket with real calls
        for (int i = 0; i < 5; i++) {
            backend.evaluate(tokenBucketRule, "exhaust-key", 1, false, "r" + i);
        }
        // Dry-run should now report denied (reflecting real empty state)
        RateDecision d = backend.evaluate(tokenBucketRule, "exhaust-key", 1, true, "peek");
        assertFalse(d.allowed(), "dry-run must reflect actual depleted state");
        assertTrue(d.retryAfterMs() > 0, "dry-run on empty bucket must return a retry hint");
    }

    @Test
    void dryRun_doesNotAffectSubsequentRealCall() {
        // Partially consume the bucket, then dry-run, then verify state is unchanged
        backend.evaluate(tokenBucketRule, "partial-key", 1, false, "r1");
        backend.evaluate(tokenBucketRule, "partial-key", 1, false, "r2");
        // 3 tokens left — dry-run should see 3-1=2 remaining
        RateDecision peek = backend.evaluate(tokenBucketRule, "partial-key", 1, true, "peek");
        assertTrue(peek.allowed());
        assertEquals(2, peek.remaining());
        // Real call must still see the pre-dry-run state (3 tokens, not 2)
        RateDecision real = backend.evaluate(tokenBucketRule, "partial-key", 1, false, "real");
        assertTrue(real.allowed());
        assertEquals(2, real.remaining(), "dry-run must not have consumed a token");
    }

    // ── Rate semantics parity (critical correctness) ──────────────────────────
    //
    // The memory backend must derive refill/leak rates from the rule as:
    //   rate = limitRequests / windowSeconds  (tokens per second)
    // NOT by treating windowSeconds as the rate directly.
    //
    // Regression guard: with the old bug (passing windowSeconds=60 as refillPerSecond=60),
    // a 5-token bucket would refill completely in 5/60 ≈ 83ms, not 60 seconds.

    @Test
    void tokenBucket_refillsAtWindowRate_notWindowSecondsRate() {
        // Rule: 5 tokens per 60 seconds → refill rate = 5/60 tokens/second = 1 token per 12s
        LimitingRule rule = new LimitingRule(
                "tb-rate", "t", AlgorithmType.TOKEN_BUCKET, 5, 60, FailurePolicy.FAIL_OPEN);

        // Exhaust bucket
        for (int i = 0; i < 5; i++) backend.evaluate(rule, "key", 1, false, "r" + i);
        assertFalse(backend.evaluate(rule, "key", 1, false, "x").allowed(), "should be exhausted");

        // Advance 12 seconds — exactly 1 token should refill (5 tokens / 60s = 1 token per 12s)
        clock.advance(12_000_000_000L); // 12 seconds
        RateDecision after12s = backend.evaluate(rule, "key", 1, false, "y");
        assertTrue(after12s.allowed(), "1 token should have refilled after 12s");
        // Remaining ≈ 0 (consumed the 1 refilled token)
        assertEquals(0, after12s.remaining());

        // Verify: if the old bug were present (60 tokens/s refill), the bucket would have
        // been fully refilled in < 100ms, not requiring 12 seconds.
    }

    @Test
    void tokenBucket_fullRefillAfterOneWindow() {
        LimitingRule rule = new LimitingRule(
                "tb-window", "t", AlgorithmType.TOKEN_BUCKET, 5, 60, FailurePolicy.FAIL_OPEN);

        // Exhaust
        for (int i = 0; i < 5; i++) backend.evaluate(rule, "key", 1, false, "r" + i);

        // After exactly one window (60s), bucket should be full again
        clock.advance(60_000_000_000L); // 60 seconds
        RateDecision d = backend.evaluate(rule, "key", 5, false, "full");
        assertTrue(d.allowed(), "full capacity should be restored after one window");
        assertEquals(0, d.remaining());
    }

    @Test
    void leakyBucket_drainsAtWindowRate_notWindowSecondsRate() {
        // Rule: capacity=3, windowSeconds=60 → drains at 3/60 = 0.05 units/second = 1 unit per 20s
        LimitingRule rule = new LimitingRule(
                "lb-rate", "t", AlgorithmType.LEAKY_BUCKET, 3, 60, FailurePolicy.FAIL_OPEN);

        // Fill bucket completely
        for (int i = 0; i < 3; i++) backend.evaluate(rule, "key", 1, false, "r" + i);
        assertFalse(backend.evaluate(rule, "key", 1, false, "x").allowed(), "should be full");

        // Advance 20 seconds — exactly 1 unit should have drained
        clock.advance(20_000_000_000L); // 20 seconds
        RateDecision after20s = backend.evaluate(rule, "key", 1, false, "y");
        assertTrue(after20s.allowed(), "1 unit should have drained after 20s");
    }

    // ── Backend name ─────────────────────────────────────────────────────────

    @Test
    void backendName_isMemory() {
        assertEquals("memory", backend.backendName());
    }

    // ── Eviction ─────────────────────────────────────────────────────────────

    @Test
    void evict_resetsLimiterState() {
        // Exhaust the limit
        for (int i = 0; i < 5; i++) {
            backend.evaluate(tokenBucketRule, "evict-key", 1, false, "r" + i);
        }
        assertFalse(backend.evaluate(tokenBucketRule, "evict-key", 1, false, "r6").allowed());

        // Evict → new limiter created → full capacity again
        backend.evict("tenant-a", "rule-tb");
        assertTrue(backend.evaluate(tokenBucketRule, "evict-key", 1, false, "r7").allowed());
    }

    // ── Per-key isolation ─────────────────────────────────────────────────────

    @Test
    void differentKeys_haveIndependentCounters() {
        // Exhaust for keyA
        for (int i = 0; i < 5; i++) {
            backend.evaluate(tokenBucketRule, "keyA", 1, false, "r" + i);
        }
        assertFalse(backend.evaluate(tokenBucketRule, "keyA", 1, false, "x").allowed());

        // keyB should still be allowed
        assertTrue(backend.evaluate(tokenBucketRule, "keyB", 1, false, "y").allowed());
    }
}
