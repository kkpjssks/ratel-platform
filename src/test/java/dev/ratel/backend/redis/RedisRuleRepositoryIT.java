package dev.ratel.backend.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.testing.RedisAvailable;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link RedisRuleRepository} against a real Redis instance.
 *
 * <p>Prerequisites: Redis must be reachable at {@code localhost:6380}:
 * <pre>
 *   docker compose up redis -d
 * </pre>
 * Tests are skipped automatically when Redis is unreachable.
 *
 * <p>NOT a Spring test — wires Lettuce and Jackson directly to keep startup fast.
 */
@RedisAvailable
class RedisRuleRepositoryIT {

    static RedisClient                             client;
    static StatefulRedisConnection<String, String> connection;
    static RedisRuleRepository                     repository;

    @BeforeAll
    static void connect() {
        String host = System.getProperty("redis.test.host", "localhost");
        int    port = Integer.parseInt(System.getProperty("redis.test.port", "6380"));
        client     = RedisClient.create(RedisURI.create("redis://" + host + ":" + port));
        connection = client.connect();
        repository = new RedisRuleRepository(connection.async(), 500, new ObjectMapper());
    }

    @AfterAll
    static void disconnect() {
        connection.close();
        client.shutdown();
    }

    @BeforeEach
    void flush() {
        connection.sync().flushdb();
    }

    // ── save / findById ───────────────────────────────────────────────────────

    @Test
    void save_persistsRule_findByIdReturnsIt() {
        LimitingRule rule = rule("r1", "tenant-a", AlgorithmType.TOKEN_BUCKET, 10, 60);
        repository.save(rule);

        Optional<LimitingRule> found = repository.findById("tenant-a", "r1");
        assertTrue(found.isPresent());
        assertEquals(rule, found.get());
    }

    @Test
    void findById_unknownRule_returnsEmpty() {
        assertTrue(repository.findById("tenant-a", "no-such-rule").isEmpty());
    }

    @Test
    void save_overwritesExistingRule() {
        LimitingRule v1 = rule("r1", "tenant-a", AlgorithmType.TOKEN_BUCKET, 10, 60);
        LimitingRule v2 = rule("r1", "tenant-a", AlgorithmType.FIXED_WINDOW,  20, 30);

        repository.save(v1);
        repository.save(v2);

        LimitingRule stored = repository.findById("tenant-a", "r1").orElseThrow();
        assertEquals(AlgorithmType.FIXED_WINDOW, stored.algorithm());
        assertEquals(20, stored.limitRequests());
    }

    // ── findAllByTenant ───────────────────────────────────────────────────────

    @Test
    void findAllByTenant_returnsOnlyThatTenantsRules() {
        repository.save(rule("r1", "tenant-a", AlgorithmType.TOKEN_BUCKET,   5, 60));
        repository.save(rule("r2", "tenant-a", AlgorithmType.FIXED_WINDOW,  10, 60));
        repository.save(rule("r3", "tenant-b", AlgorithmType.SLIDING_WINDOW, 7, 60));

        List<LimitingRule> tenantA = repository.findAllByTenant("tenant-a");
        assertEquals(2, tenantA.size());
        assertTrue(tenantA.stream().allMatch(r -> r.tenantId().equals("tenant-a")));

        List<LimitingRule> tenantB = repository.findAllByTenant("tenant-b");
        assertEquals(1, tenantB.size());
        assertEquals("r3", tenantB.get(0).ruleId());
    }

    @Test
    void findAllByTenant_noRules_returnsEmptyList() {
        assertTrue(repository.findAllByTenant("unknown-tenant").isEmpty());
    }

    // ── delete ────────────────────────────────────────────────────────────────

    @Test
    void delete_removesRule_findByIdReturnsEmpty() {
        repository.save(rule("r1", "tenant-a", AlgorithmType.TOKEN_BUCKET, 5, 60));
        repository.delete("tenant-a", "r1");
        assertTrue(repository.findById("tenant-a", "r1").isEmpty());
    }

    @Test
    void delete_doesNotAffectOtherRulesInTenant() {
        repository.save(rule("r1", "tenant-a", AlgorithmType.TOKEN_BUCKET, 5, 60));
        repository.save(rule("r2", "tenant-a", AlgorithmType.FIXED_WINDOW,  5, 60));

        repository.delete("tenant-a", "r1");

        assertTrue(repository.findById("tenant-a", "r1").isEmpty());
        assertTrue(repository.findById("tenant-a", "r2").isPresent());
    }

    @Test
    void delete_nonExistentRule_isIdempotent() {
        assertDoesNotThrow(() -> repository.delete("tenant-a", "no-such-rule"));
    }

    // ── tenant isolation ──────────────────────────────────────────────────────

    @Test
    void rulesForDifferentTenantsAreIsolated() {
        repository.save(rule("shared-id", "tenant-a", AlgorithmType.TOKEN_BUCKET, 10, 60));
        repository.save(rule("shared-id", "tenant-b", AlgorithmType.LEAKY_BUCKET, 20, 30));

        LimitingRule a = repository.findById("tenant-a", "shared-id").orElseThrow();
        LimitingRule b = repository.findById("tenant-b", "shared-id").orElseThrow();

        assertEquals(AlgorithmType.TOKEN_BUCKET, a.algorithm());
        assertEquals(AlgorithmType.LEAKY_BUCKET, b.algorithm());
        assertEquals(10, a.limitRequests());
        assertEquals(20, b.limitRequests());
    }

    // ── all algorithm types round-trip ────────────────────────────────────────

    @Test
    void allAlgorithmTypes_serializeAndDeserializeCorrectly() {
        for (AlgorithmType algo : AlgorithmType.values()) {
            LimitingRule rule = rule("rule-" + algo, "tenant-ser", algo, 5, 60);
            repository.save(rule);
            LimitingRule loaded = repository.findById("tenant-ser", "rule-" + algo).orElseThrow();
            assertEquals(algo, loaded.algorithm(), "algorithm mismatch for " + algo);
            assertEquals(FailurePolicy.FAIL_OPEN, loaded.failurePolicy());
        }
    }

    // ── Redis key format ──────────────────────────────────────────────────────

    @Test
    void redisKey_usesExpectedHashStructure() {
        repository.save(rule("r1", "acme", AlgorithmType.TOKEN_BUCKET, 5, 60));

        assertTrue(connection.sync().exists(RedisRuleRepository.KEY_PREFIX + "acme") > 0,
                "hash key ratel:rules:acme must exist in Redis");
        assertNotNull(connection.sync().hget(RedisRuleRepository.KEY_PREFIX + "acme", "r1"),
                "field 'r1' must exist in the hash");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static LimitingRule rule(String ruleId, String tenantId,
                                      AlgorithmType algo, long limit, long window) {
        return new LimitingRule(ruleId, tenantId, algo, limit, window, FailurePolicy.FAIL_OPEN);
    }
}
