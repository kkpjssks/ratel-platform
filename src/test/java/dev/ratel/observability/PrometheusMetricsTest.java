package dev.ratel.observability;

import dev.ratel.backend.InMemoryLimiterBackend;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link RatelMetrics} correctly records Micrometer metrics
 * after real check-endpoint traffic.
 *
 * <p>Assertions use the {@link MeterRegistry} API directly — this is the
 * recommended approach for metric validation in {@code @SpringBootTest} tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class PrometheusMetricsTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate      rest;
    @Autowired RuleRepository        ruleRepository;
    @Autowired MeterRegistry         registry;
    @Autowired InMemoryLimiterBackend backend;

    static final String CHECK_KEY = "test-check-key";
    static final String TENANT    = "tenant-test";
    // Unique rule per test class — limit=1 so a single call exhausts the bucket
    static final String RULE_ID   = "metrics-rule";

    @BeforeEach
    void seedRule() {
        // Evict any cached limiter so each test gets a fresh bucket with the correct parameters.
        backend.evict(TENANT, RULE_ID);
        // windowSeconds=1 → refillPerSecond=1 → takes ~1 s to refill one token.
        // Two back-to-back HTTP calls complete in well under 1 s, so the second call
        // will always find the bucket empty and be denied.
        ruleRepository.save(new LimitingRule(
                RULE_ID, TENANT, AlgorithmType.TOKEN_BUCKET, 1, 1, FailurePolicy.FAIL_OPEN));
    }

    // ── ratel.check.requests counter ─────────────────────────────────────────

    @Test
    void checkRequests_counter_recordsAllowedRequest() {
        // Use a unique key per test to avoid inter-test state pollution in the limiter
        ResponseEntity<String> r = doCheck("user:allowed-" + System.nanoTime());
        assertEquals(200, r.getStatusCode().value(), "expected 200 from check: " + r.getBody());

        Counter counter = registry.find(RatelMetrics.CHECK_REQUESTS)
                .tag("allowed", "true")
                .counter();

        assertNotNull(counter, "ratel.check.requests{allowed=true} must be registered");
        assertTrue(counter.count() >= 1.0);
    }

    @Test
    void checkRequests_counter_recordsDeniedRequest() {
        String key = "user:deny-" + System.nanoTime();
        // Limit=1: first call allowed, second call denied
        ResponseEntity<String> first  = doCheck(key);
        ResponseEntity<String> second = doCheck(key);

        assertEquals(200, first.getStatusCode().value(),
                "1st request must be allowed: " + first.getBody());
        assertEquals(429, second.getStatusCode().value(),
                "2nd request must be denied (limit=1): " + second.getBody());

        Counter denied = registry.find(RatelMetrics.CHECK_REQUESTS)
                .tag("allowed", "false")
                .counter();

        assertNotNull(denied, "ratel.check.requests{allowed=false} must be registered after a 429");
        assertTrue(denied.count() >= 1.0);
    }

    @Test
    void checkRequests_counter_includesAlgorithmTag() {
        doCheck("user:algo-" + System.nanoTime());

        assertNotNull(
                registry.find(RatelMetrics.CHECK_REQUESTS).tag("algorithm", "token_bucket").counter(),
                "algorithm tag must reflect the rule's AlgorithmType");
    }

    // ── ratel.check.latency timer ─────────────────────────────────────────────

    @Test
    void checkLatency_timer_isRecordedPerRequest() {
        doCheck("user:timer-" + System.nanoTime());

        Timer timer = registry.find(RatelMetrics.CHECK_LATENCY)
                .tag("algorithm", "token_bucket")
                .timer();

        assertNotNull(timer, "ratel.check.latency timer must be registered");
        assertTrue(timer.count() >= 1L);
        assertTrue(timer.totalTime(java.util.concurrent.TimeUnit.NANOSECONDS) > 0);
    }

    // ── ratel.backend.failures counter ───────────────────────────────────────

    @Test
    void backendFailures_counter_absentWhenNoFailures() {
        doCheck("user:nofail-" + System.nanoTime());

        assertNull(registry.find(RatelMetrics.BACKEND_FAILURES).counter(),
                "ratel.backend.failures must not be registered when backend has not failed");
    }

    // ── Both allowed and denied counted separately ────────────────────────────

    @Test
    void checkRequests_bothAllowedAndDenied_trackedSeparately() {
        String key = "user:both-" + System.nanoTime();
        ResponseEntity<String> allowedResp = doCheck(key);
        ResponseEntity<String> deniedResp  = doCheck(key);

        assertEquals(200, allowedResp.getStatusCode().value(),
                "first call must be allowed: " + allowedResp.getBody());
        assertEquals(429, deniedResp.getStatusCode().value(),
                "second call must be denied: " + deniedResp.getBody());

        assertNotNull(
                registry.find(RatelMetrics.CHECK_REQUESTS).tag("allowed", "true").counter(),
                "allowed counter must exist");
        assertNotNull(
                registry.find(RatelMetrics.CHECK_REQUESTS).tag("allowed", "false").counter(),
                "denied counter must exist");
    }

    // ── ratel.redis.noscript.recoveries counter (unit, no Spring context needed) ─

    /**
     * {@link RatelMetrics#recordNoscriptRecovery} must increment
     * {@code ratel.redis.noscript.recoveries{algorithm=<algo>}}.
     * Tested with a {@link SimpleMeterRegistry} to keep it fast and isolated.
     */
    @Test
    void noscriptRecovery_counter_incrementedWithAlgorithmTag() {
        var localRegistry = new SimpleMeterRegistry();
        var localProps = new dev.ratel.config.properties.RatelProperties(
                new dev.ratel.config.properties.RatelProperties.ServerProperties(0),
                new dev.ratel.config.properties.RatelProperties.SecurityProperties("k", null, "AUTH_REQUIRED"),
                new dev.ratel.config.properties.RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new dev.ratel.config.properties.RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null, null);
        var localMetrics = new RatelMetrics(localRegistry, localProps);

        localMetrics.recordNoscriptRecovery("token_bucket");
        localMetrics.recordNoscriptRecovery("token_bucket");
        localMetrics.recordNoscriptRecovery("fixed_window");

        Counter tbCounter = localRegistry.find(RatelMetrics.REDIS_NOSCRIPT)
                .tag("algorithm", "token_bucket").counter();
        Counter fwCounter = localRegistry.find(RatelMetrics.REDIS_NOSCRIPT)
                .tag("algorithm", "fixed_window").counter();

        assertNotNull(tbCounter, "noscript counter for token_bucket must be registered");
        assertEquals(2.0, tbCounter.count(), 0.001);
        assertNotNull(fwCounter, "noscript counter for fixed_window must be registered");
        assertEquals(1.0, fwCounter.count(), 0.001);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ResponseEntity<String> doCheck(String key) {
        String payload = """
                {"tenantId":"%s","key":"%s","ruleId":"%s"}
                """.formatted(TENANT, key, RULE_ID);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Api-Key", CHECK_KEY);
        return rest.exchange("http://localhost:" + port + "/v1/check",
                HttpMethod.POST, new HttpEntity<>(payload, headers), String.class);
    }
}
