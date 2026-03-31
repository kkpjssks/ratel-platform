package dev.ratel.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.backend.redis.RedisRuleRepository;
import dev.ratel.config.properties.RatelProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import java.time.Duration;

/**
 * Lettuce Redis client and repository beans.
 *
 * <p>Activated on all profiles except {@code test} (which uses in-memory stubs).
 */
@Configuration
@Profile("!test")
public class RedisConfig {

    private final RatelProperties props;

    public RedisConfig(RatelProperties props) {
        this.props = props;
    }

    @Bean(destroyMethod = "shutdown")
    public RedisClient redisClient() {
        var redis = props.redis();
        var uri   = RedisURI.create(redis.uri());
        var client = RedisClient.create(uri);
        client.setOptions(io.lettuce.core.ClientOptions.builder()
                // Reject commands immediately when the connection is down rather than
                // queuing them in memory indefinitely.  Without this, a sustained Redis
                // outage causes Lettuce to accumulate commands up to Integer.MAX_VALUE —
                // an OOM risk.  REJECT_COMMANDS makes the FAIL_OPEN/FAIL_CLOSED policy
                // fire fast instead of stacking up in memory.
                .disconnectedBehavior(
                        io.lettuce.core.ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                // Bound the in-flight command queue.  Even with REJECT_COMMANDS, Lettuce
                // buffers commands that arrive between a detected disconnect and the
                // first REJECT.  128 is generous for a rate-limit hot path; breaching
                // it throws a RedisException (triggering the failure policy correctly).
                .requestQueueSize(128)
                // Reconnect automatically after a connection loss (default: true, made explicit).
                .autoReconnect(true)
                .socketOptions(io.lettuce.core.SocketOptions.builder()
                        .connectTimeout(Duration.ofMillis(redis.connectTimeoutMs()))
                        // TCP keep-alive — detects half-open connections and triggers
                        // reconnect rather than waiting for a command timeout.
                        .keepAlive(io.lettuce.core.SocketOptions.KeepAliveOptions.builder()
                                .enable()
                                .build())
                        .build())
                .build());
        return client;
    }

    @Bean(destroyMethod = "close")
    public StatefulRedisConnection<String, String> redisConnection(RedisClient redisClient) {
        return redisClient.connect();
    }

    @Bean
    public RedisAsyncCommands<String, String> redisAsyncCommands(
            StatefulRedisConnection<String, String> connection) {
        return connection.async();
    }

    /**
     * Redis-backed rule repository.
     *
     * <p>Uses {@link RedisAsyncCommands} rather than the blocking sync API so that
     * admin-path operations share the async pipeline without holding Lettuce's
     * channel write-lock across a Redis round-trip.
     */
    @Bean
    @Primary
    public RedisRuleRepository redisRuleRepository(
            RedisAsyncCommands<String, String> async, ObjectMapper objectMapper) {
        return new RedisRuleRepository(async, props.redis().commandTimeoutMs(), objectMapper);
    }
}
