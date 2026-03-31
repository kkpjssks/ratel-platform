package dev.ratel.observability;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.RateDecision;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the {@link RatelMetrics} paths not exercised by {@link PrometheusMetricsTest}:
 * <ul>
 *   <li>{@link RatelMetrics#recordCircuitOpen()} — circuit-breaker open transition</li>
 *   <li>{@link RatelMetrics#recordCircuitClosed()} — circuit-breaker closed transition</li>
 *   <li>High-cardinality mode — {@code tenant} and {@code rule} tags added to metrics</li>
 * </ul>
 */
class RatelMetricsExtendedTest {

    SimpleMeterRegistry registry;
    RatelMetrics        metrics;

    private static RatelProperties propsWithHighCardinality(boolean highCard) {
        return new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("k", null, "AUTH_REQUIRED"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                new RatelProperties.MetricsProperties(highCard),
                null);
    }

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics  = new RatelMetrics(registry, propsWithHighCardinality(false));
    }

    // ── Circuit-breaker counters ──────────────────────────────────────────────

    @Test
    void recordCircuitOpen_incrementsOpenTransitionCounter() {
        metrics.recordCircuitOpen();
        metrics.recordCircuitOpen();

        Counter counter = registry.find(RatelMetrics.REDIS_CIRCUIT)
                .tag("state", "open").counter();

        assertNotNull(counter, "ratel.redis.circuit.transitions{state=open} must be registered");
        assertEquals(2.0, counter.count(), 0.001);
    }

    @Test
    void recordCircuitClosed_incrementsClosedTransitionCounter() {
        metrics.recordCircuitClosed();

        Counter counter = registry.find(RatelMetrics.REDIS_CIRCUIT)
                .tag("state", "closed").counter();

        assertNotNull(counter, "ratel.redis.circuit.transitions{state=closed} must be registered");
        assertEquals(1.0, counter.count(), 0.001);
    }

    @Test
    void circuitOpen_and_closed_areTrackedIndependently() {
        metrics.recordCircuitOpen();
        metrics.recordCircuitOpen();
        metrics.recordCircuitClosed();

        Counter open   = registry.find(RatelMetrics.REDIS_CIRCUIT).tag("state", "open").counter();
        Counter closed = registry.find(RatelMetrics.REDIS_CIRCUIT).tag("state", "closed").counter();

        assertNotNull(open);
        assertNotNull(closed);
        assertEquals(2.0, open.count(),   0.001);
        assertEquals(1.0, closed.count(), 0.001);
    }

    // ── High-cardinality mode ─────────────────────────────────────────────────

    @Test
    void recordCheckResult_highCardinalityEnabled_addsTenantAndRuleTags() {
        var highCardRegistry = new SimpleMeterRegistry();
        var highCardMetrics  = new RatelMetrics(highCardRegistry, propsWithHighCardinality(true));

        RateDecision decision = RateDecision.allowed("token_bucket", 42, "my-rule", "memory", "req-1");
        Timer.Sample sample = Timer.start(highCardRegistry);
        highCardMetrics.recordCheckResult(sample, decision, "acme", "my-rule");

        // Counter must include tenant and rule tags
        Counter counter = highCardRegistry.find(RatelMetrics.CHECK_REQUESTS)
                .tag("allowed",   "true")
                .tag("algorithm", "token_bucket")
                .tag("tenant",    "acme")
                .tag("rule",      "my-rule")
                .counter();

        assertNotNull(counter, "high-cardinality counter must include tenant and rule tags");
        assertEquals(1.0, counter.count(), 0.001);
    }

    @Test
    void recordCheckResult_highCardinalityEnabled_timerIncludesTenantAndRuleTags() {
        var highCardRegistry = new SimpleMeterRegistry();
        var highCardMetrics  = new RatelMetrics(highCardRegistry, propsWithHighCardinality(true));

        RateDecision decision = RateDecision.allowed("fixed_window", 5, "fw-rule", "memory", "req-2");
        Timer.Sample sample = Timer.start(highCardRegistry);
        highCardMetrics.recordCheckResult(sample, decision, "beta", "fw-rule");

        Timer timer = highCardRegistry.find(RatelMetrics.CHECK_LATENCY)
                .tag("algorithm", "fixed_window")
                .tag("tenant",    "beta")
                .tag("rule",      "fw-rule")
                .timer();

        assertNotNull(timer, "high-cardinality timer must include tenant and rule tags");
        assertEquals(1L, timer.count());
    }
}
