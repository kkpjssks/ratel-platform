package dev.ratel.observability;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.RateDecision;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * Centralised Micrometer metrics for the rate-limit platform.
 *
 * <h3>Counters</h3>
 * <dl>
 *   <dt>{@code ratel.check.requests}</dt>
 *   <dd>Every evaluated check — default tags: {@code allowed}, {@code algorithm},
 *       {@code backend}. When {@code ratel.metrics.high-cardinality-tags=true},
 *       also adds {@code tenant} and {@code rule}.</dd>
 *   <dt>{@code ratel.backend.failures}</dt>
 *   <dd>Requests served by a failure-policy fallback — tags: {@code policy}
 *       ({@code fail-open}|{@code fail-closed}).</dd>
 *   <dt>{@code ratel.redis.noscript.recoveries}</dt>
 *   <dd>EVALSHA calls that received a NOSCRIPT error from Redis, indicating the
 *       Lua script cache was flushed (typically by a Redis restart or
 *       {@code SCRIPT FLUSH}). The script is transparently reloaded and the
 *       request retried with {@code EVAL}. A sustained non-zero rate warrants
 *       investigation — tag: {@code algorithm}.</dd>
 *   <dt>{@code ratel.redis.circuit.transitions}</dt>
 *   <dd>Circuit-breaker state transitions — tag: {@code state} ({@code open}|{@code closed}).
 *       An {@code open} event means consecutive Redis failures exceeded the threshold;
 *       a {@code closed} event means a half-open probe succeeded and normal operation
 *       has resumed.</dd>
 * </dl>
 *
 * <h3>Timers</h3>
 * <dl>
 *   <dt>{@code ratel.check.latency}</dt>
 *   <dd>End-to-end latency of the {@code /v1/check} evaluation path —
 *       default tags: {@code algorithm}, {@code backend}. When
 *       {@code ratel.metrics.high-cardinality-tags=true}, also adds
 *       {@code tenant} and {@code rule}.</dd>
 * </dl>
 *
 * <h3>Cardinality note</h3>
 * {@code tenant} and {@code rule} are unbounded tag values — enabling them in
 * production can cause cardinality explosion in Prometheus/TSDB. Keep
 * {@code ratel.metrics.high-cardinality-tags=false} (the default) in production;
 * enable only in development or low-tenant environments.
 */
@Component
public class RatelMetrics {

    public static final String CHECK_REQUESTS   = "ratel.check.requests";
    public static final String CHECK_LATENCY    = "ratel.check.latency";
    public static final String BACKEND_FAILURES = "ratel.backend.failures";
    public static final String REDIS_NOSCRIPT   = "ratel.redis.noscript.recoveries";
    public static final String REDIS_CIRCUIT    = "ratel.redis.circuit.transitions";

    private final MeterRegistry registry;
    private final boolean       highCardinalityTags;

    public RatelMetrics(MeterRegistry registry, RatelProperties props) {
        this.registry = registry;
        var metrics = props.metrics();
        this.highCardinalityTags = metrics != null && metrics.highCardinalityTags();
    }

    /** Start a latency sample — call {@link #recordCheckResult} to stop it. */
    public Timer.Sample startTimer() {
        return Timer.start(registry);
    }

    /**
     * Records the outcome of one check evaluation.
     *
     * @param sample    the timer sample started with {@link #startTimer()}
     * @param decision  the rate-limit decision
     * @param tenantId  tenant from the request body
     * @param ruleId    rule from the request body
     */
    public void recordCheckResult(Timer.Sample sample, RateDecision decision,
                                   String tenantId, String ruleId) {
        Timer.Builder latencyBuilder = Timer.builder(CHECK_LATENCY)
                .tag("algorithm", decision.algorithm())
                .tag("backend",   decision.backend());
        if (highCardinalityTags) {
            latencyBuilder = latencyBuilder
                    .tag("tenant", tenantId)
                    .tag("rule",   ruleId);
        }
        sample.stop(latencyBuilder.register(registry));

        // Build counter tags
        String[] counterTags = highCardinalityTags
                ? new String[]{"allowed", String.valueOf(decision.allowed()),
                               "algorithm", decision.algorithm(),
                               "backend",   decision.backend(),
                               "tenant",    tenantId,
                               "rule",      ruleId}
                : new String[]{"allowed", String.valueOf(decision.allowed()),
                               "algorithm", decision.algorithm(),
                               "backend",   decision.backend()};
        registry.counter(CHECK_REQUESTS, counterTags).increment();

        if (decision.backend().startsWith("fail-")) {
            registry.counter(BACKEND_FAILURES,
                    "policy", decision.backend()
            ).increment();
        }
    }

    /**
     * Increments the NOSCRIPT recovery counter for the given algorithm.
     *
     * <p>Called by {@link dev.ratel.backend.redis.RedisLimiterBackend} whenever an
     * EVALSHA call receives a NOSCRIPT error, indicating the Redis script cache was
     * flushed. A non-zero sustained rate warrants investigation.
     *
     * @param algorithm algorithm name (e.g. {@code "token_bucket"})
     */
    public void recordNoscriptRecovery(String algorithm) {
        registry.counter(REDIS_NOSCRIPT, "algorithm", algorithm).increment();
    }

    /**
     * Increments the circuit-breaker open-transition counter.
     * Called when consecutive Redis failures cross the threshold.
     */
    public void recordCircuitOpen() {
        registry.counter(REDIS_CIRCUIT, "state", "open").increment();
    }

    /**
     * Increments the circuit-breaker closed-transition counter.
     * Called when a half-open probe succeeds and normal operation resumes.
     */
    public void recordCircuitClosed() {
        registry.counter(REDIS_CIRCUIT, "state", "closed").increment();
    }
}
