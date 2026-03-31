package dev.ratel.backend.redis;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.observability.RatelMetrics;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.UUID;

/**
 * Test helper that wires a {@link RedisLimiterBackend} without a Spring context.
 */
class RedisLimiterBackendIT_Fixture {

    private final RedisClient                        client;
    private final RedisAsyncCommands<String, String> async;
    private final RedisLimiterBackend                backend;

    RedisLimiterBackendIT_Fixture(RedisClient client, RedisAsyncCommands<String, String> async) {
        this.client  = client;
        this.async   = async;
        this.backend = buildBackend(async, 500);
    }

    RateDecision evaluate(LimitingRule rule, String key, int tokens, boolean dryRun) {
        return backend.evaluate(rule, key, tokens, dryRun, UUID.randomUUID().toString());
    }

    void exhaust(LimitingRule rule, String key, int times) {
        for (int i = 0; i < times; i++) {
            evaluate(rule, key, 1, false);
        }
    }

    /**
     * Returns a backend whose underlying connection has been closed, so every
     * command fails immediately — simulating a Redis outage without needing a
     * second (unreachable) server.
     */
    RedisLimiterBackend backendWithBrokenConnection() {
        StatefulRedisConnection<String, String> conn = client.connect();
        RedisAsyncCommands<String, String> brokenAsync = conn.async();
        conn.close();
        return buildBackend(brokenAsync, 50);
    }

    /**
     * Returns a broken backend with a short circuit-breaker probe interval
     * (50 ms instead of 10 s) so tests can exercise the half-open transition
     * without sleeping.
     */
    RedisLimiterBackend backendWithBrokenConnectionAndShortCb(int cbFailureThreshold,
                                                               long cbProbeIntervalMs) {
        StatefulRedisConnection<String, String> conn = client.connect();
        RedisAsyncCommands<String, String> brokenAsync = conn.async();
        conn.close();
        return buildBackend(brokenAsync, 50, cbFailureThreshold, cbProbeIntervalMs);
    }

    /** Returns a working backend with a custom circuit-breaker probe interval. */
    RedisLimiterBackend backendWithShortCb(int cbFailureThreshold, long cbProbeIntervalMs) {
        return buildBackend(async, 500, cbFailureThreshold, cbProbeIntervalMs);
    }

    private static RedisLimiterBackend buildBackend(RedisAsyncCommands<String, String> commands,
                                                     int commandTimeoutMs) {
        var props = makeProps(commandTimeoutMs);
        return new RedisLimiterBackend(commands, new LuaScripts(), props,
                new RatelMetrics(new SimpleMeterRegistry(), props));
    }

    private static RedisLimiterBackend buildBackend(RedisAsyncCommands<String, String> commands,
                                                     int commandTimeoutMs,
                                                     int cbFailureThreshold,
                                                     long cbProbeIntervalMs) {
        var props = makeProps(commandTimeoutMs);
        return new RedisLimiterBackend(commands, new LuaScripts(), props,
                new RatelMetrics(new SimpleMeterRegistry(), props),
                cbFailureThreshold, cbProbeIntervalMs);
    }

    private static RatelProperties makeProps(int commandTimeoutMs) {
        String host = System.getProperty("redis.test.host", "localhost");
        int    port = Integer.parseInt(System.getProperty("redis.test.port", "6380"));
        return new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("test-key", null, "INTERNAL_ONLY"),
                new RatelProperties.RedisProperties("redis://" + host + ":" + port, 500, commandTimeoutMs),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null,
                null);
    }
}
