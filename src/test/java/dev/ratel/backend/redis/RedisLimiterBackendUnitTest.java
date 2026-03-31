package dev.ratel.backend.redis;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.observability.RatelMetrics;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RedisLimiterBackend} covering branches that cannot be reached
 * through the integration tests (which require a live Redis instance and may be skipped).
 *
 * <p>Uses method-name-based custom Mockito Answers to avoid Mockito's
 * limited support for generic varargs methods ({@code V[]...}) in Lettuce's
 * {@code evalsha}/{@code eval} signatures.
 *
 * <p>Covers:
 * <ul>
 *   <li>Script-load failure during construction → SHA null → EVAL fallback</li>
 *   <li>Non-NOSCRIPT EVALSHA exception → failure policy applied</li>
 *   <li>NOSCRIPT detected via cause message → EVAL recovery</li>
 *   <li>Null top-level message with NOSCRIPT in cause → EVAL recovery</li>
 *   <li>Null cause message → not NOSCRIPT → failure policy applied</li>
 *   <li>{@code toLong()} Integer and String result variants</li>
 *   <li>All four algorithm types dispatched through the switch</li>
 *   <li>{@code onSuccess()} closes circuit and records metric when failures existed</li>
 *   <li>{@code onFailure()} re-opens circuit after a failed half-open probe</li>
 *   <li>{@code backendName()} returns "redis"</li>
 * </ul>
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class RedisLimiterBackendUnitTest {

    private static final RatelProperties PROPS = makeProps(200);

    // ── Construction: loadScript failure → SHA null → EVAL fallback ──────────

    @Test
    void loadScript_failure_isSilent_andFirstCallUsesEval() throws Exception {
        AtomicInteger scriptLoadCalls = new AtomicInteger(0);
        AtomicInteger evalCalls       = new AtomicInteger(0);
        AtomicInteger evalshaaCalls   = new AtomicInteger(0);

        RedisFuture<String> failLoad  = futureThrowing(new RuntimeException("Redis unavailable"));
        RedisFuture<String> goodLoad  = futureOf("newsha1234567890abcdef1234567890abcdef12");
        RedisFuture<Object> evalOk    = futureOf(List.of(1L, 9L, 0L));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> scriptLoadCalls.incrementAndGet() <= 4 ? failLoad : goodLoad;
                    case "evalsha"    -> { evalshaaCalls.incrementAndGet(); yield evalOk; }
                    case "eval"       -> { evalCalls.incrementAndGet();     yield evalOk; }
                    default           -> null;
                });

        RedisLimiterBackend backend = buildBackend(async);

        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r1");

        assertTrue(d.allowed(), "EVAL fallback after loadScript failure must allow");
        assertEquals("redis", d.backend());
        assertEquals(0, evalshaaCalls.get(), "evalsha must NOT be called when SHA is null");
        assertTrue(evalCalls.get() > 0,     "eval must be called as fallback");
    }

    // ── eval(): non-NOSCRIPT exception re-thrown → failure policy applied ─────

    @Test
    void eval_nonNoscriptException_failOpen_allowsRequest() throws Exception {
        RedisFuture<Object> fail = futureThrowing(
                new RuntimeException("WRONGTYPE Operation against a key holding the wrong kind of value"));

        RedisLimiterBackend backend = buildBackendWithEvalBehavior(fail);

        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r1");

        assertTrue(d.allowed(), "FAIL_OPEN on non-NOSCRIPT error must allow the request");
        assertEquals("fail-open", d.backend());
    }

    @Test
    void eval_nonNoscriptException_failClosed_deniesRequest() throws Exception {
        RedisFuture<Object> fail = futureThrowing(new RuntimeException("WRONGTYPE error"));

        RedisLimiterBackend backend = buildBackendWithEvalBehavior(fail);

        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_CLOSED), "k", 1, false, "r1");

        assertFalse(d.allowed(), "FAIL_CLOSED on non-NOSCRIPT error must deny the request");
        assertEquals("fail-closed", d.backend());
    }

    // ── isNoscript(): NOSCRIPT detected via cause message ────────────────────

    @Test
    void isNoscript_detectedViaCause_triggersEvalFallback() throws Exception {
        AtomicInteger evalCalls = new AtomicInteger(0);

        // Wrapping exception's message has no "NOSCRIPT"; cause's message does
        RuntimeException cause    = new RuntimeException("NOSCRIPT No matching script. Please use EVAL.");
        RuntimeException wrapping = new RuntimeException("Lettuce command failed", cause);

        RedisFuture<Object> evalshaFail = futureThrowing(wrapping);
        RedisFuture<Object> evalOk      = futureOf(List.of(1L, 4L, 0L));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> futureOf("sha1234567890abcdef1234567890abcdef12345");
                    case "evalsha"    -> evalshaFail;
                    case "eval"       -> { evalCalls.incrementAndGet(); yield evalOk; }
                    default           -> null;
                });

        RedisLimiterBackend backend = buildBackend(async);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "NOSCRIPT detected via cause must trigger EVAL fallback");
        assertEquals("redis", d.backend());
        assertTrue(evalCalls.get() > 0, "eval must be called after NOSCRIPT-via-cause recovery");
    }

    @Test
    void isNoscript_nullTopLevelMessage_noscriptInCause_triggersEvalFallback() throws Exception {
        AtomicInteger evalCalls = new AtomicInteger(0);

        RuntimeException nullMsgEx = new RuntimeException(
                (String) null, new RuntimeException("NOSCRIPT scripts were flushed from cache"));

        RedisFuture<Object> evalshaFail = futureThrowing(nullMsgEx);
        RedisFuture<Object> evalOk      = futureOf(List.of(1L, 4L, 0L));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> futureOf("sha2abc123456789012345678901234567890ab");
                    case "evalsha"    -> evalshaFail;
                    case "eval"       -> { evalCalls.incrementAndGet(); yield evalOk; }
                    default           -> null;
                });

        RedisLimiterBackend backend = buildBackend(async);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "null top-level message with NOSCRIPT cause must trigger recovery");
        assertTrue(evalCalls.get() > 0);
    }

    @Test
    void isNoscript_causeHasNullMessage_notNoscript_appliesFailurePolicy() throws Exception {
        AtomicInteger evalCalls = new AtomicInteger(0);

        // Cause exists but its message is null — not a NOSCRIPT error
        RuntimeException nullCauseMsg = new RuntimeException("some error",
                new RuntimeException((String) null));

        RedisFuture<Object> evalshaFail = futureThrowing(nullCauseMsg);
        RedisFuture<Object> evalOk      = futureOf(List.of(1L, 4L, 0L));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> futureOf("sha3abc123456789012345678901234567890ab");
                    case "evalsha"    -> evalshaFail;
                    case "eval"       -> { evalCalls.incrementAndGet(); yield evalOk; }
                    default           -> null;
                });

        RedisLimiterBackend backend = buildBackend(async);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "cause with null message must not trigger NOSCRIPT recovery; failure policy must apply");
        assertEquals("fail-open", d.backend());
        assertEquals(0, evalCalls.get(), "eval must NOT be called — this is a non-NOSCRIPT failure policy response");
    }

    // ── isNoscript(): cause with non-null, non-NOSCRIPT message ──────────────

    @Test
    void isNoscript_causeWithNonNoscriptMessage_appliesFailurePolicy() throws Exception {
        // cause is not null, cause.getMessage() is not null, but doesn't contain "NOSCRIPT"
        // → isNoscript() returns false → failure policy applied
        RuntimeException cause    = new RuntimeException("connection timeout");
        RuntimeException wrapping = new RuntimeException("Redis command failed", cause);

        RedisFuture<Object> evalshaFail = futureThrowing(wrapping);
        RedisLimiterBackend backend = buildBackendWithEvalBehavior(evalshaFail);

        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "non-NOSCRIPT cause must not trigger EVAL recovery; failure policy applies");
        assertEquals("fail-open", d.backend());
    }

    // ── toLong(): Integer and String result variants ──────────────────────────

    @Test
    void parse_toleratesIntegerResultFromRedis() throws Exception {
        // allowed=Integer(1), remaining=Integer(5), retryAfterMs=Integer(0)
        RedisFuture<Object> intResult = futureOf(
                List.of(Integer.valueOf(1), Integer.valueOf(5), Integer.valueOf(0)));

        RedisLimiterBackend backend = buildBackendWithEvalBehavior(intResult);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "Integer allowed=1 must be parsed as allowed");
        assertEquals(5L, d.remaining(), "Integer remaining=5 must be parsed correctly");
    }

    @Test
    void parse_toleratesStringResultFromRedis() throws Exception {
        // denied: allowed="0", remaining="0", retryAfterMs="3000"
        RedisFuture<Object> strResult = futureOf(List.of("0", "0", "3000"));

        RedisLimiterBackend backend = buildBackendWithEvalBehavior(strResult);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertFalse(d.allowed(), "String '0' for allowed must be parsed as denied");
        assertEquals(3000L, d.retryAfterMs(), "String retryAfterMs='3000' must be parsed as 3000L");
    }

    @Test
    void parse_unknownTypeInResult_treatedAsZero() throws Exception {
        // The third element is an unknown type — toLong() should return 0L (the fallback branch).
        // allowed=1L (allowed), remaining=5L, retryAfterMs=Object (unknown → 0L)
        RedisFuture<Object> unknownResult = futureOf(List.of(1L, 5L, new Object()));

        RedisLimiterBackend backend = buildBackendWithEvalBehavior(unknownResult);
        RateDecision d = backend.evaluate(tokenBucketRule(FailurePolicy.FAIL_OPEN), "k", 1, false, "r");

        assertTrue(d.allowed(), "allowed=1L must be parsed as allowed");
        assertEquals(5L, d.remaining(), "remaining=5L must be parsed correctly");
        assertEquals(0L, d.retryAfterMs(), "unknown type must fall through to return 0L");
    }

    // ── All four algorithm types dispatched correctly ─────────────────────────

    @Test
    void evaluate_allAlgorithmTypes_eachRoutedCorrectly() throws Exception {
        RedisFuture<Object> ok = futureOf(List.of(1L, 9L, 0L));
        RedisLimiterBackend backend = buildBackendWithEvalBehavior(ok);

        for (AlgorithmType algo : AlgorithmType.values()) {
            LimitingRule rule = new LimitingRule("r", "t", algo, 10, 60, FailurePolicy.FAIL_OPEN);
            RateDecision d = backend.evaluate(rule, "key", 1, false, "req");
            assertTrue(d.allowed(), "algorithm " + algo + " must be dispatched and return allowed");
            assertEquals("redis", d.backend());
        }
    }

    // ── onSuccess(): closes circuit and records metric when failures existed ──

    @Test
    void onSuccess_closesCircuit_afterPriorFailures() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicReference<RedisFuture<Object>> evalBehavior =
                new AtomicReference<>(futureThrowing(new RuntimeException("connection refused")));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> futureOf("sha1234567890abcdef1234567890abcdef12345");
                    case "evalsha", "eval" -> evalBehavior.get();
                    default -> null;
                });

        // threshold=2, probe interval=5ms
        RedisLimiterBackend backend = buildBackend(async, registry, 2, 5L);
        LimitingRule rule = tokenBucketRule(FailurePolicy.FAIL_OPEN);

        // Two failures → circuit opens
        backend.evaluate(rule, "k", 1, false, "f1");
        backend.evaluate(rule, "k", 1, false, "f2");

        assertEquals(1.0, circuitCount(registry, "open"), "circuit must be open after threshold failures");

        // Wait for probe interval to elapse
        Thread.sleep(30L);

        // Switch to success — probe succeeds → circuit closes
        evalBehavior.set(futureOf(List.of(1L, 9L, 0L)));
        RateDecision probe = backend.evaluate(rule, "k", 1, false, "probe");

        assertTrue(probe.allowed(), "probe against live backend must return allowed");
        assertEquals("redis", probe.backend(), "circuit must close after successful probe");
        assertEquals(1.0, circuitCount(registry, "closed"),
                "circuit-closed metric must be incremented after successful probe");
    }

    // ── onFailure(): re-opens circuit after a failed probe (since == MAX_VALUE) ─

    @Test
    void onFailure_reOpensCircuit_afterFailedHalfOpenProbe() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        // Always fail — covers open, probe, and re-open phases
        RedisFuture<Object> alwaysFail = futureThrowing(new RuntimeException("Redis still down"));

        RedisAsyncCommands<String, String> async = mkAsync(
                invName -> switch (invName) {
                    case "scriptLoad" -> futureOf("sha2234567890abcdef1234567890abcdef12345");
                    case "evalsha", "eval" -> alwaysFail;
                    default -> null;
                });

        // threshold=2, probe interval=5ms
        RedisLimiterBackend backend = buildBackend(async, registry, 2, 5L);
        LimitingRule rule = tokenBucketRule(FailurePolicy.FAIL_CLOSED);

        // Open circuit
        backend.evaluate(rule, "k", 1, false, "f1");
        backend.evaluate(rule, "k", 1, false, "f2");

        // Wait for probe interval
        Thread.sleep(30L);

        // Probe is claimed (openSinceMs → MAX_VALUE) but fails
        // → onFailure() sees since == MAX_VALUE → re-opens with current timestamp
        backend.evaluate(rule, "k", 1, false, "probe-fail");

        // Immediately after: circuit must still be open (openSinceMs = T_probe, now ≈ T_probe)
        long start = System.currentTimeMillis();
        RateDecision d = backend.evaluate(rule, "k", 1, false, "post-probe");
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(elapsed < 100L,
                "post-probe call must return without Redis I/O (circuit still open); elapsed=" + elapsed + "ms");
        assertFalse(d.allowed(), "FAIL_CLOSED + open circuit must deny");
        assertEquals("fail-closed", d.backend());
    }

    // ── backendName ──────────────────────────────────────────────────────────

    @Test
    void backendName_returnsRedis() throws Exception {
        RedisLimiterBackend backend = buildBackendWithEvalBehavior(futureOf(List.of(1L, 0L, 0L)));
        assertEquals("redis", backend.backendName());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Creates a mock {@link RedisAsyncCommands} that dispatches by method name via a
     * {@code Function<String, RedisFuture<?>>}, bypassing Mockito's broken generic-varargs
     * argument-matcher handling for {@code evalsha}/{@code eval}.
     */
    private static RedisAsyncCommands<String, String> mkAsync(
            java.util.function.Function<String, RedisFuture<?>> handler) {
        return mock(RedisAsyncCommands.class, invocation -> handler.apply(invocation.getMethod().getName()));
    }

    /** Backend where scriptLoad always succeeds and eval/evalsha always returns the given future. */
    private RedisLimiterBackend buildBackendWithEvalBehavior(RedisFuture<Object> evalResult) throws Exception {
        RedisFuture<String> sha = futureOf("sha1234567890abcdef1234567890abcdef12345");
        RedisAsyncCommands<String, String> async = mkAsync(
                name -> switch (name) {
                    case "scriptLoad" -> sha;
                    case "evalsha", "eval" -> evalResult;
                    default -> null;
                });
        return buildBackend(async);
    }

    private RedisLimiterBackend buildBackend(RedisAsyncCommands<String, String> commands) {
        return buildBackend(commands, new SimpleMeterRegistry(), 100, 60_000L);
    }

    private RedisLimiterBackend buildBackend(RedisAsyncCommands<String, String> commands,
                                              SimpleMeterRegistry registry,
                                              int threshold, long probeMs) {
        RatelMetrics metrics = new RatelMetrics(registry, PROPS);
        LuaScripts scripts = new LuaScripts();
        return new RedisLimiterBackend(commands, scripts, PROPS, metrics, threshold, probeMs);
    }

    private static LimitingRule tokenBucketRule(FailurePolicy fp) {
        return new LimitingRule("unit-rule", "tenant-unit", AlgorithmType.TOKEN_BUCKET, 10, 60, fp);
    }

    private static double circuitCount(SimpleMeterRegistry registry, String state) {
        return registry.counter(RatelMetrics.REDIS_CIRCUIT, "state", state).count();
    }

    private static RatelProperties makeProps(int timeoutMs) {
        return new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("test-key", null, "INTERNAL_ONLY"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, timeoutMs),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null, null);
    }

    private static <T> RedisFuture<T> futureOf(T value) {
        RedisFuture fut = mock(RedisFuture.class);
        try {
            lenient().when(fut.get(anyLong(), any(TimeUnit.class))).thenReturn(value);
        } catch (Exception ignored) { }
        return (RedisFuture<T>) fut;
    }

    private static <T> RedisFuture<T> futureThrowing(Throwable ex) {
        RedisFuture fut = mock(RedisFuture.class);
        try {
            lenient().when(fut.get(anyLong(), any(TimeUnit.class))).thenThrow(ex);
        } catch (Exception ignored) { }
        return (RedisFuture<T>) fut;
    }
}
