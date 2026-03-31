package dev.ratel.backend.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.async.RedisAsyncCommands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RedisRuleRepository} covering error paths not reachable via
 * the integration tests.
 *
 * <p>Covers:
 * <ul>
 *   <li>{@code findById}: corrupt JSON stored in Redis → returns {@code Optional.empty()} and logs</li>
 *   <li>{@code findAllByTenant}: one corrupt JSON entry in the hash → entry skipped, valid ones returned</li>
 *   <li>{@code await()}: Redis command timeout/exception → wrapped in {@code IllegalStateException}</li>
 *   <li>{@code serialize()}: Jackson serialisation failure → wrapped in {@code IllegalStateException}</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings({"unchecked", "rawtypes"})
class RedisRuleRepositoryUnitTest {

    @Mock
    RedisAsyncCommands<String, String> async;

    @Mock
    ObjectMapper objectMapper;

    private RedisRuleRepository repository;

    @BeforeEach
    void setUp() {
        repository = new RedisRuleRepository(async, 200, objectMapper);
    }

    // ── findById: corrupt JSON → empty Optional ───────────────────────────────

    @Test
    void findById_corruptJson_returnsEmpty() throws Exception {
        String corruptJson = "not-valid-json{{";
        doReturn(futureOf(corruptJson)).when(async).hget(anyString(), anyString());
        when(objectMapper.readValue(eq(corruptJson), eq(LimitingRule.class)))
                .thenThrow(new TestJsonProcessingException("corrupt"));

        Optional<LimitingRule> result = repository.findById("tenant-a", "rule-1");

        assertTrue(result.isEmpty(), "corrupt JSON must produce an empty Optional");
    }

    // ── findAllByTenant: corrupt entry skipped ────────────────────────────────

    @Test
    void findAllByTenant_corruptJsonEntry_isSkippedAndValidEntriesReturned() throws Exception {
        LimitingRule validRule = new LimitingRule(
                "rule-ok", "tenant-a", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_OPEN);
        String validJson   = "{\"valid\":true}";
        String corruptJson = "{{corrupt}}";

        Map<String, String> hashEntries = Map.of(
                "rule-ok",     validJson,
                "rule-broken", corruptJson
        );
        doReturn(futureOf(hashEntries)).when(async).hgetall(anyString());

        // valid JSON deserialises successfully
        when(objectMapper.readValue(eq(validJson), eq(LimitingRule.class))).thenReturn(validRule);
        // corrupt JSON throws
        when(objectMapper.readValue(eq(corruptJson), eq(LimitingRule.class)))
                .thenThrow(new TestJsonProcessingException("bad json"));

        List<LimitingRule> rules = repository.findAllByTenant("tenant-a");

        assertEquals(1, rules.size(), "only the valid entry must be returned");
        assertEquals("rule-ok", rules.get(0).ruleId());
    }

    // ── await(): Redis command failure → IllegalStateException ────────────────

    @Test
    void findById_redisCommandFailure_throwsIllegalStateException() throws Exception {
        doReturn(futureThrowing(new RuntimeException("Redis connection lost")))
                .when(async).hget(anyString(), anyString());

        assertThrows(IllegalStateException.class,
                () -> repository.findById("tenant-a", "rule-1"),
                "await() must wrap Redis exceptions in IllegalStateException");
    }

    @Test
    void findAllByTenant_redisCommandFailure_throwsIllegalStateException() throws Exception {
        doReturn(futureThrowing(new RuntimeException("Redis timeout")))
                .when(async).hgetall(anyString());

        assertThrows(IllegalStateException.class,
                () -> repository.findAllByTenant("tenant-a"));
    }

    @Test
    void save_redisCommandFailure_throwsIllegalStateException() throws Exception {
        LimitingRule rule = new LimitingRule(
                "r1", "tenant-a", AlgorithmType.FIXED_WINDOW, 5, 60, FailurePolicy.FAIL_OPEN);
        when(objectMapper.writeValueAsString(any())).thenReturn("{\"json\":true}");
        doReturn(futureThrowing(new RuntimeException("Redis unavailable")))
                .when(async).hset(anyString(), anyString(), anyString());

        assertThrows(IllegalStateException.class, () -> repository.save(rule));
    }

    // ── serialize(): Jackson write failure → IllegalStateException ────────────

    @Test
    void save_jacksonSerializationFailure_throwsIllegalStateException() throws Exception {
        LimitingRule rule = new LimitingRule(
                "r1", "tenant-a", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_OPEN);
        when(objectMapper.writeValueAsString(any()))
                .thenThrow(new TestJsonProcessingException("cannot serialize"));

        assertThrows(IllegalStateException.class, () -> repository.save(rule),
                "serialize() must wrap Jackson exceptions in IllegalStateException");
    }

    // ── delete: Redis command failure → IllegalStateException ─────────────────

    @Test
    void delete_redisCommandFailure_throwsIllegalStateException() throws Exception {
        doReturn(futureThrowing(new RuntimeException("Redis unavailable")))
                .when(async).hdel(anyString(), anyString());

        assertThrows(IllegalStateException.class,
                () -> repository.delete("tenant-a", "rule-1"));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static <T> RedisFuture<T> futureOf(T value) throws Exception {
        RedisFuture fut = mock(RedisFuture.class);
        lenient().when(fut.get(anyLong(), any(TimeUnit.class))).thenReturn(value);
        return (RedisFuture<T>) fut;
    }

    private static <T> RedisFuture<T> futureThrowing(Throwable ex) throws Exception {
        RedisFuture fut = mock(RedisFuture.class);
        lenient().when(fut.get(anyLong(), any(TimeUnit.class))).thenThrow(ex);
        return (RedisFuture<T>) fut;
    }

    /**
     * Concrete subclass of {@link JsonProcessingException} needed for test stubbing
     * since {@code JsonProcessingException} is abstract.
     */
    private static class TestJsonProcessingException extends JsonProcessingException {
        TestJsonProcessingException(String msg) {
            super(msg);
        }
    }
}
