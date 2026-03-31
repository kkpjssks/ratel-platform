package dev.ratel.testing;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.net.Socket;

/**
 * JUnit 5 {@link ExecutionCondition} that skips a test class or method when
 * Redis is not reachable on the configured host/port.
 *
 * <p>The Redis address is read from system properties (set by Maven Surefire):
 * <ul>
 *   <li>{@code redis.test.host} — default {@code localhost}</li>
 *   <li>{@code redis.test.port} — default {@code 6380}</li>
 * </ul>
 *
 * <p>This lets the test suite run on any machine: CI environments that start
 * a Redis container (e.g. via {@code docker compose up redis -d} or
 * {@code docker run -d -p 6380:6379 redis:7-alpine})
 * will exercise full Redis coverage; developer machines without Redis will skip
 * gracefully rather than fail noisily.
 *
 * @see RedisAvailable
 */
public class RedisAvailableCondition implements ExecutionCondition {

    static final String HOST_PROP = "redis.test.host";
    static final String PORT_PROP = "redis.test.port";

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        String host = System.getProperty(HOST_PROP, "localhost");
        int    port = Integer.parseInt(System.getProperty(PORT_PROP, "6380"));

        if (isReachable(host, port)) {
            return ConditionEvaluationResult.enabled(
                    "Redis is reachable at " + host + ":" + port);
        }
        return ConditionEvaluationResult.disabled(
                "Redis not reachable at " + host + ":" + port
                        + " — start Redis with: docker compose up redis -d");
    }

    static boolean isReachable(String host, int port) {
        try (var socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
