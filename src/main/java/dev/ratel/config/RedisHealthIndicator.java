package dev.ratel.config;

import dev.ratel.config.properties.RatelProperties;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Exposes Redis connectivity as an actuator health component.
 *
 * <p>Appears at {@code /actuator/health/redis} and is rolled into the
 * top-level {@code /actuator/health} status, which drives Kubernetes
 * readiness probes.
 *
 * <h3>Connection sharing</h3>
 * This indicator shares the same Lettuce {@code StatefulRedisConnection} as
 * {@link dev.ratel.backend.redis.RedisLimiterBackend}. Lettuce multiplexes all
 * commands over a single Netty channel, so health-check PINGs and rate-limit
 * Lua scripts compete for the same write slot. The effect is negligible at
 * normal health-check intervals (typically 10–30 s), but operators running
 * health checks very frequently (< 1 s) on a high-throughput service should
 * be aware. A separate connection for health checks would eliminate this
 * coupling at the cost of a second Redis connection per node.
 *
 * <h3>Timeout</h3>
 * Uses an async PING with a bounded timeout (same {@code commandTimeoutMs}
 * as the backend) so the health-check thread is never blocked indefinitely.
 */
@Component("redis")
@Profile("!test")
public class RedisHealthIndicator implements HealthIndicator {

    private static final String BACKEND    = "backend";
    private static final String REDIS      = "redis";
    private static final String LATENCY_MS = "latencyMs";

    private final RedisAsyncCommands<String, String> async;
    private final long                               timeoutMs;

    public RedisHealthIndicator(RedisAsyncCommands<String, String> async,
                                RatelProperties props) {
        this.async     = async;
        this.timeoutMs = props.redis().commandTimeoutMs();
    }

    @Override
    public Health health() {
        long start = System.currentTimeMillis();
        try {
            String pong = async.ping().get(timeoutMs, TimeUnit.MILLISECONDS);
            long latencyMs = System.currentTimeMillis() - start;
            if ("PONG".equalsIgnoreCase(pong)) {
                return Health.up()
                        .withDetail(BACKEND, REDIS)
                        .withDetail(LATENCY_MS, latencyMs)
                        .build();
            }
            return Health.down()
                    .withDetail("reason", "unexpected PING response: " + pong)
                    .withDetail(LATENCY_MS, latencyMs)
                    .build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Health.down(e).withDetail(BACKEND, REDIS).build();
        } catch (Exception e) {
            long latencyMs = System.currentTimeMillis() - start;
            return Health.down(e)
                    .withDetail(BACKEND, REDIS)
                    .withDetail(LATENCY_MS, latencyMs)
                    .build();
        }
    }
}
