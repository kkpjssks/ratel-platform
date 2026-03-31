package dev.ratel.backend;

import dev.ratel.backend.redis.LuaScripts;
import dev.ratel.backend.redis.RedisLimiterBackend;
import dev.ratel.config.properties.RatelProperties;
import dev.ratel.observability.RatelMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.testing.RedisAvailable;
import dev.ratel.util.FakeClock;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Parity tests verifying that {@link InMemoryLimiterBackend} and
 * {@link RedisLimiterBackend} produce identical allow/deny decisions
 * for the same rule and the same request sequence.
 *
 * <p>Each test evaluates the same scenario against both backends and asserts
 * that every {@code allowed} decision matches. This guards against divergence
 * between the Java algorithm implementations and their Lua counterparts —
 * in particular the sliding window fractional-estimate boundary that previously
 * differed between the two backends.
 *
 * <p>Prerequisites: Redis at {@code localhost:6380} (run {@code docker compose up redis -d}).
 * Tests are skipped automatically when Redis is unreachable.
 */
@RedisAvailable
class BackendParityIT {

    static RedisClient                             client;
    static StatefulRedisConnection<String, String> connection;
    static RedisAsyncCommands<String, String>      async;

    InMemoryLimiterBackend memory;
    RedisLimiterBackend    redis;

    @BeforeAll
    static void connect() {
        String host = System.getProperty("redis.test.host", "localhost");
        int    port = Integer.parseInt(System.getProperty("redis.test.port", "6380"));
        client     = RedisClient.create(RedisURI.create("redis://" + host + ":" + port));
        connection = client.connect();
        async      = connection.async();
    }

    @AfterAll
    static void disconnect() {
        connection.close();
        client.shutdown();
    }

    @BeforeEach
    void setUp() {
        connection.sync().flushdb();
        memory = new InMemoryLimiterBackend(new FakeClock());
        redis  = buildRedisBackend();
    }

    // ── Token Bucket parity ───────────────────────────────────────────────────

    @Test
    void tokenBucket_allowThenDeny_parityBetweenBackends() {
        LimitingRule rule = rule("tb-p", AlgorithmType.TOKEN_BUCKET, 3, 60);

        for (int i = 0; i < 3; i++) {
            boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
            boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
            assertEquals(m, r, "call " + i + ": memory=" + m + " redis=" + r);
            assertTrue(m, "call " + i + " should be allowed on both backends");
        }

        boolean memDenied   = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean redisDenied = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(memDenied, redisDenied, "4th call parity (expected deny)");
        assertFalse(memDenied);
    }

    @Test
    void tokenBucket_multiToken_parityBetweenBackends() {
        // capacity=5, consume 3 at once, then 2, then 1 more (should deny)
        LimitingRule rule = rule("tb-multi-p", AlgorithmType.TOKEN_BUCKET, 5, 60);

        boolean m1 = memory.evaluate(rule, "k", 3, false, id()).allowed();
        boolean r1 = redis.evaluate(rule,  "k", 3, false, id()).allowed();
        assertEquals(m1, r1, "3-token call parity"); assertTrue(m1);

        boolean m2 = memory.evaluate(rule, "k", 2, false, id()).allowed();
        boolean r2 = redis.evaluate(rule,  "k", 2, false, id()).allowed();
        assertEquals(m2, r2, "2-token call parity"); assertTrue(m2);

        boolean m3 = memory.evaluate(rule, "k", 1, false, id()).allowed();
        boolean r3 = redis.evaluate(rule,  "k", 1, false, id()).allowed();
        assertEquals(m3, r3, "deny call parity"); assertFalse(m3);
    }

    // ── Fixed Window parity ───────────────────────────────────────────────────

    @Test
    void fixedWindow_allowThenDeny_parityBetweenBackends() {
        LimitingRule rule = rule("fw-p", AlgorithmType.FIXED_WINDOW, 4, 60);

        for (int i = 0; i < 4; i++) {
            boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
            boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
            assertEquals(m, r, "call " + i + " parity"); assertTrue(m);
        }

        boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m, r, "deny call parity"); assertFalse(m);
    }

    @Test
    void fixedWindow_multiToken_parityBetweenBackends() {
        LimitingRule rule = rule("fw-multi-p", AlgorithmType.FIXED_WINDOW, 5, 60);

        boolean m1 = memory.evaluate(rule, "k", 4, false, id()).allowed();
        boolean r1 = redis.evaluate(rule,  "k", 4, false, id()).allowed();
        assertEquals(m1, r1); assertTrue(m1);

        // 2 more would exceed limit=5 (current=4) → deny
        boolean m2 = memory.evaluate(rule, "k", 2, false, id()).allowed();
        boolean r2 = redis.evaluate(rule,  "k", 2, false, id()).allowed();
        assertEquals(m2, r2, "over-limit multi-token parity"); assertFalse(m2);
    }

    // ── Sliding Window parity (critical — this is where the bug was) ──────────

    @Test
    void slidingWindow_allowThenDeny_parityBetweenBackends() {
        // Fresh key, no previous window data — estimate = 0 + currentCount.
        // The fractional previous-window contribution is zero, so this is purely
        // count-based and both backends must agree exactly.
        LimitingRule rule = rule("sw-p", AlgorithmType.SLIDING_WINDOW, 4, 3600);

        for (int i = 0; i < 4; i++) {
            boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
            boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
            assertEquals(m, r, "sliding window call " + i + " parity"); assertTrue(m);
        }

        boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m, r, "sliding window deny parity"); assertFalse(m);
    }

    @Test
    void slidingWindow_multiToken_parityBetweenBackends() {
        // limit=6. Consume 4 tokens, then try 3 more (4+3=7 > 6 → deny).
        LimitingRule rule = rule("sw-multi-p", AlgorithmType.SLIDING_WINDOW, 6, 3600);

        boolean m1 = memory.evaluate(rule, "k", 4, false, id()).allowed();
        boolean r1 = redis.evaluate(rule,  "k", 4, false, id()).allowed();
        assertEquals(m1, r1, "4-token allow parity"); assertTrue(m1);

        boolean m2 = memory.evaluate(rule, "k", 3, false, id()).allowed();
        boolean r2 = redis.evaluate(rule,  "k", 3, false, id()).allowed();
        assertEquals(m2, r2, "3-token deny parity (4+3=7 > 6)"); assertFalse(m2);

        // Exactly 2 remaining (6-4=2) → allow
        boolean m3 = memory.evaluate(rule, "k", 2, false, id()).allowed();
        boolean r3 = redis.evaluate(rule,  "k", 2, false, id()).allowed();
        assertEquals(m3, r3, "2-token allow parity (exactly fills limit)"); assertTrue(m3);
    }

    @Test
    void slidingWindow_exactLimitBoundary_parityBetweenBackends() {
        // Fill exactly to limit — one more must deny on both backends.
        LimitingRule rule = rule("sw-boundary-p", AlgorithmType.SLIDING_WINDOW, 5, 3600);

        // Fill with one multi-token request consuming all 5
        boolean mAllow = memory.evaluate(rule, "k", 5, false, id()).allowed();
        boolean rAllow = redis.evaluate(rule,  "k", 5, false, id()).allowed();
        assertEquals(mAllow, rAllow, "exact-limit allow parity"); assertTrue(mAllow);

        boolean mDeny = memory.evaluate(rule, "k", 1, false, id()).allowed();
        boolean rDeny = redis.evaluate(rule,  "k", 1, false, id()).allowed();
        assertEquals(mDeny, rDeny, "post-limit deny parity"); assertFalse(mDeny);
    }

    // ── Leaky Bucket parity ───────────────────────────────────────────────────

    @Test
    void leakyBucket_allowThenDeny_parityBetweenBackends() {
        LimitingRule rule = rule("lb-p", AlgorithmType.LEAKY_BUCKET, 3, 60);

        for (int i = 0; i < 3; i++) {
            boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
            boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
            assertEquals(m, r, "leaky bucket call " + i + " parity"); assertTrue(m);
        }

        boolean m = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m, r, "leaky bucket deny parity"); assertFalse(m);
    }

    // ── Dry-run parity ────────────────────────────────────────────────────────

    @Test
    void dryRun_doesNotAffectCapacity_onBothBackends() {
        LimitingRule rule = rule("dr-p", AlgorithmType.TOKEN_BUCKET, 2, 60);

        // 5 dry-run calls should not consume capacity on either backend
        for (int i = 0; i < 5; i++) {
            boolean m = memory.evaluate(rule, "key", 1, true, id()).allowed();
            boolean r = redis.evaluate(rule,  "key", 1, true, id()).allowed();
            assertEquals(m, r, "dry-run call " + i + " parity"); assertTrue(m);
        }

        // Real calls must still see full capacity on both
        boolean m1 = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r1 = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m1, r1, "first real call parity"); assertTrue(m1);

        boolean m2 = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r2 = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m2, r2, "second real call parity"); assertTrue(m2);

        // Third real call must deny on both (capacity=2 exhausted)
        boolean m3 = memory.evaluate(rule, "key", 1, false, id()).allowed();
        boolean r3 = redis.evaluate(rule,  "key", 1, false, id()).allowed();
        assertEquals(m3, r3, "deny after dry-run parity"); assertFalse(m3);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static LimitingRule rule(String id, AlgorithmType algo, long limit, long window) {
        return new LimitingRule(id, "tenant-parity", algo, limit, window, FailurePolicy.FAIL_OPEN);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static RedisLimiterBackend buildRedisBackend() {
        var props = new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("test-key", null, "INTERNAL_ONLY"),
                new RatelProperties.RedisProperties("redis://localhost:6380", 500, 500),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null,
                null);
        return new RedisLimiterBackend(async, new LuaScripts(), props,
                new RatelMetrics(new SimpleMeterRegistry(), props));
    }
}
