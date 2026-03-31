package dev.ratel.backend.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Redis-backed {@link RuleRepository} using a Hash-per-tenant layout:
 *
 * <pre>
 *   Key:   ratel:rules:{tenantId}   (Redis Hash)
 *   Field: {ruleId}
 *   Value: JSON-serialised {@link LimitingRule}
 * </pre>
 *
 * <p>Rules survive application restarts because they are stored in Redis.
 *
 * <h3>Async API</h3>
 * All Redis calls use {@link RedisAsyncCommands} and block on the returned
 * {@link java.util.concurrent.CompletableFuture} with a bounded timeout.
 * This avoids holding Lettuce's channel write-lock for the duration of a
 * Redis RTT, which would contend with the hot-path async eval commands in
 * {@link RedisLimiterBackend}.
 */
public class RedisRuleRepository implements RuleRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisRuleRepository.class);

    static final String KEY_PREFIX = "ratel:rules:";

    private final RedisAsyncCommands<String, String> async;
    private final long                               commandTimeoutMs;
    private final ObjectMapper                       objectMapper;

    public RedisRuleRepository(RedisAsyncCommands<String, String> async,
                                long commandTimeoutMs,
                                ObjectMapper objectMapper) {
        this.async            = async;
        this.commandTimeoutMs = commandTimeoutMs;
        this.objectMapper     = objectMapper;
    }

    @Override
    public Optional<LimitingRule> findById(String tenantId, String ruleId) {
        String json = await(async.hget(key(tenantId), ruleId));
        if (json == null) return Optional.empty();
        try {
            return Optional.of(objectMapper.readValue(json, LimitingRule.class));
        } catch (JsonProcessingException e) {
            log.error("Skipping corrupt rule JSON [tenant={} ruleId={}]: {}", tenantId, ruleId, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public List<LimitingRule> findAllByTenant(String tenantId) {
        Map<String, String> entries = await(async.hgetall(key(tenantId)));
        return entries.entrySet().stream()
                .flatMap(entry -> {
                    try {
                        return java.util.stream.Stream.of(
                                objectMapper.readValue(entry.getValue(), LimitingRule.class));
                    } catch (JsonProcessingException e) {
                        log.error("Skipping corrupt rule JSON [tenant={} ruleId={}]: {}",
                                tenantId, entry.getKey(), e.getMessage());
                        return java.util.stream.Stream.empty();
                    }
                })
                .toList();
    }

    @Override
    public LimitingRule save(LimitingRule rule) {
        await(async.hset(key(rule.tenantId()), rule.ruleId(), serialize(rule)));
        return rule;
    }

    @Override
    public void delete(String tenantId, String ruleId) {
        await(async.hdel(key(tenantId), ruleId));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private <T> T await(io.lettuce.core.RedisFuture<T> future) {
        try {
            return future.get(commandTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Redis rule repository command timed out or failed", e);
        }
    }

    private static String key(String tenantId) {
        return KEY_PREFIX + tenantId;
    }

    private String serialize(LimitingRule rule) {
        try {
            return objectMapper.writeValueAsString(rule);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize rule: " + rule.ruleId(), e);
        }
    }

}
