package dev.ratel.backend;

import dev.ratel.algorithm.FixedWindowRateLimiter;
import dev.ratel.algorithm.LeakyBucketRateLimiter;
import dev.ratel.algorithm.SlidingWindowRateLimiter;
import dev.ratel.algorithm.TokenBucketRateLimiter;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.util.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link LimiterBackend} backed by the existing algorithm implementations.
 *
 * <p>One {@link dev.ratel.algorithm.RateLimiter} instance is cached per rule
 * (keyed by {@code tenantId:ruleId}). Calling {@link #evict} invalidates
 * the cached instance — required after a rule's config is updated or deleted.
 *
 * <p>This backend is single-node and is only active under the {@code test} profile.
 * Production uses {@link dev.ratel.backend.redis.RedisLimiterBackend} instead.
 */
@Component
public class InMemoryLimiterBackend implements LimiterBackend {

    private static final Logger log = LoggerFactory.getLogger(InMemoryLimiterBackend.class);

    private final ConcurrentHashMap<String, dev.ratel.algorithm.RateLimiter> cache =
            new ConcurrentHashMap<>();

    private final Clock clock;

    public InMemoryLimiterBackend(Clock clock) {
        this.clock = clock;
    }

    @Override
    public RateDecision evaluate(LimitingRule rule, String key, int tokens,
                                 boolean dryRun, String requestId) {
        if (dryRun) {
            var limiter = cache.computeIfAbsent(
                    cacheKey(rule.tenantId(), rule.ruleId()),
                    k -> createLimiter(rule));
            long nowNanos = clock.nowNanos();
            dev.ratel.algorithm.RateDecision peek = limiter.peekAcquire(key, nowNanos, tokens);
            log.debug("dry-run peek [ruleId={} key={}]: allowed={} remaining={}",
                    rule.ruleId(), key, peek.allowed(), peek.remainingTokens());
            if (peek.allowed()) {
                return RateDecision.allowed(
                        peek.algorithm(), peek.remainingTokens(),
                        rule.ruleId(), backendName(), requestId);
            }
            return RateDecision.denied(
                    peek.algorithm(), peek.retryAfterNanos() / 1_000_000L,
                    rule.ruleId(), backendName(), requestId);
        }

        var limiter = cache.computeIfAbsent(
                cacheKey(rule.tenantId(), rule.ruleId()),
                k -> createLimiter(rule));

        long nowNanos = clock.nowNanos();

        // Single O(1) atomic multi-token acquire — replaces the old O(n) per-token loop.
        dev.ratel.algorithm.RateDecision result = tokens == 1
                ? limiter.tryAcquire(key, nowNanos)          // fast path for the common case
                : limiter.tryAcquireMulti(key, nowNanos, tokens);

        if (result.allowed()) {
            return RateDecision.allowed(
                    result.algorithm(),
                    result.remainingTokens(),
                    rule.ruleId(),
                    backendName(),
                    requestId);
        } else {
            long retryAfterMs = result.retryAfterNanos() / 1_000_000L;
            return RateDecision.denied(
                    result.algorithm(),
                    retryAfterMs,
                    rule.ruleId(),
                    backendName(),
                    requestId);
        }
    }

    @Override
    public String backendName() {
        return "memory";
    }

    /**
     * Removes the cached limiter for a rule.
     * Must be called when a rule is updated or deleted so the old state is discarded.
     */
    public void evict(String tenantId, String ruleId) {
        cache.remove(cacheKey(tenantId, ruleId));
    }

    private dev.ratel.algorithm.RateLimiter createLimiter(LimitingRule rule) {
        return switch (rule.algorithm()) {
            // forRule() computes the correct fractional rate: capacity / windowSeconds per second.
            // Do NOT pass windowSeconds as refillPerSecond/leakPerSecond — that is a 36× semantic error.
            case TOKEN_BUCKET   -> TokenBucketRateLimiter.forRule(rule.limitRequests(), rule.windowSeconds());
            case FIXED_WINDOW   -> new FixedWindowRateLimiter(rule.limitRequests(), rule.windowSeconds());
            case SLIDING_WINDOW -> new SlidingWindowRateLimiter(rule.limitRequests(), rule.windowSeconds());
            case LEAKY_BUCKET   -> LeakyBucketRateLimiter.forRule(rule.limitRequests(), rule.windowSeconds());
        };
    }

    private static String cacheKey(String tenantId, String ruleId) {
        return tenantId + ":" + ruleId;
    }
}
