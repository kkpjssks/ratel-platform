package dev.ratel;

import dev.ratel.algorithm.LimiterStats;
import dev.ratel.algorithm.RateDecision;
import dev.ratel.util.FakeClock;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 1 smoke tests — verify the domain model compiles and behaves correctly.
 * No algorithm implementation is exercised here; that starts in Phase 2.
 */
class SmokeTest {

    @Test
    void rateDecision_allowFactory() {
        RateDecision d = RateDecision.allow(99, "token_bucket");
        assertTrue(d.allowed());
        assertEquals(99, d.remainingTokens());
        assertEquals(0L, d.retryAfterNanos());
        assertEquals("token_bucket", d.algorithm());
    }

    @Test
    void rateDecision_denyFactory() {
        RateDecision d = RateDecision.deny(500_000_000L, "fixed_window");
        assertFalse(d.allowed());
        assertEquals(0L, d.remainingTokens());
        assertEquals(500_000_000L, d.retryAfterNanos());
        assertEquals("fixed_window", d.algorithm());
    }

    @Test
    void rateDecision_directConstructor() {
        RateDecision d = new RateDecision(true, 42, 0, "leaky_bucket");
        assertTrue(d.allowed());
        assertEquals(42, d.remainingTokens());
    }

    @Test
    void limiterStats_fieldsAccessible() {
        LimiterStats s = new LimiterStats("sliding_window", 3, 100, 95, 5);
        assertEquals("sliding_window", s.algorithm());
        assertEquals(3, s.activeKeys());
        assertEquals(100, s.totalRequests());
        assertEquals(95, s.allowedRequests());
        assertEquals(5, s.deniedRequests());
    }

    @Test
    void fakeClock_advancesTime() {
        FakeClock clock = new FakeClock(1_000L);
        assertEquals(1_000L, clock.nowNanos());

        clock.advance(500_000_000L);   // +0.5 s
        assertEquals(500_001_000L, clock.nowNanos());

        clock.setNanos(0L);
        assertEquals(0L, clock.nowNanos());
    }

    @Test
    void fakeClock_defaultStartsAtZero() {
        FakeClock clock = new FakeClock();
        assertEquals(0L, clock.nowNanos());
    }
}
