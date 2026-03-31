package dev.ratel.config;

import dev.ratel.config.properties.RatelProperties;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RedisHealthIndicator}.
 *
 * <p>{@code RedisHealthIndicator} is {@code @Profile("!test")} so it is excluded from
 * the Spring test context. These tests instantiate it directly with mocked dependencies
 * to cover every branch of {@link RedisHealthIndicator#health()}.
 */
@ExtendWith(MockitoExtension.class)
class RedisHealthIndicatorTest {

    @Mock RedisAsyncCommands<String, String> async;
    @Mock RedisFuture<String> pingFuture;

    RedisHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        RatelProperties props = new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("admin-key", null, "AUTH_REQUIRED"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null, null);
        indicator = new RedisHealthIndicator(async, props);
        when(async.ping()).thenReturn(pingFuture);
    }

    // ── Happy path ────────────────────────────────────────────────────────────

    @Test
    void health_pongResponse_returnsUp() throws Exception {
        when(pingFuture.get(anyLong(), any(TimeUnit.class))).thenReturn("PONG");

        Health health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("redis", health.getDetails().get("backend"));
        assertNotNull(health.getDetails().get("latencyMs"));
    }

    // ── Unexpected response ───────────────────────────────────────────────────

    @Test
    void health_unexpectedPingResponse_returnsDown() throws Exception {
        when(pingFuture.get(anyLong(), any(TimeUnit.class))).thenReturn("UNEXPECTED");

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertTrue(health.getDetails().toString().contains("UNEXPECTED"));
    }

    // ── InterruptedException ─────────────────────────────────────────────────

    @Test
    void health_interruptedException_returnsDownAndSetsInterruptFlag() throws Exception {
        when(pingFuture.get(anyLong(), any(TimeUnit.class)))
                .thenThrow(new InterruptedException("ping interrupted"));

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertEquals("redis", health.getDetails().get("backend"));
        // The indicator calls Thread.currentThread().interrupt() — verify the flag is set
        assertTrue(Thread.currentThread().isInterrupted(),
                "interrupted flag must be set after InterruptedException");
        Thread.interrupted(); // clear flag after assertion to avoid polluting other tests
    }

    // ── Generic exception (timeout, connection failure, etc.) ─────────────────

    @Test
    void health_executionException_returnsDown() throws Exception {
        when(pingFuture.get(anyLong(), any(TimeUnit.class)))
                .thenThrow(new ExecutionException("Redis unreachable", new RuntimeException("refused")));

        Health health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertEquals("redis", health.getDetails().get("backend"));
        assertNotNull(health.getDetails().get("latencyMs"));
    }
}
