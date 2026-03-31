package dev.ratel.api.v1;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.RateDecision;
import dev.ratel.observability.RatelMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CheckControllerTest {

    @Autowired  MockMvc       mvc;
    @Autowired  MeterRegistry registry;

    @MockBean   LimiterBackend   backend;
    @MockBean   RuleRepository   ruleRepository;

    static final String CHECK_KEY  = "test-check-key";
    static final String ADMIN_KEY  = "test-admin-key";
    static final String TENANT     = "tenant-test";
    static final String RULE_ID    = "api-default";

    LimitingRule defaultRule = new LimitingRule(
            RULE_ID, TENANT, AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_OPEN);

    @BeforeEach
    void setUp() {
        when(ruleRepository.findById(TENANT, RULE_ID))
                .thenReturn(Optional.of(defaultRule));
    }

    // ── 200 Allowed ────────────────────────────────────────────────────────────

    @Test
    void check_allowed_returns200() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("token_bucket", 99, RULE_ID, "memory", "req-1"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:1", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(true))
                .andExpect(jsonPath("$.remaining").value(99))
                .andExpect(jsonPath("$.algorithm").value("token_bucket"))
                .andExpect(jsonPath("$.backend").value("memory"));
    }

    // ── 429 Denied ─────────────────────────────────────────────────────────────

    @Test
    void check_denied_returns429WithRetryAfterHeader() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.denied("token_bucket", 30_000L, RULE_ID, "memory", "req-2"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:2", RULE_ID)))
                .andExpect(status().is(429))
                .andExpect(header().string("Retry-After", "30"))
                .andExpect(jsonPath("$.allowed").value(false))
                .andExpect(jsonPath("$.retryAfterMs").value(30000));
    }

    // ── 401 Missing key ────────────────────────────────────────────────────────

    @Test
    void check_noApiKey_returns401() throws Exception {
        mvc.perform(post("/v1/check")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:3", RULE_ID)))
                .andExpect(status().isUnauthorized());
    }

    // ── 403 Wrong tenant ───────────────────────────────────────────────────────

    @Test
    void check_wrongTenant_returns403() throws Exception {
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("other-tenant", "user:4", RULE_ID)))
                .andExpect(status().isForbidden());
    }

    // ── 404 Rule not found ─────────────────────────────────────────────────────

    @Test
    void check_unknownRule_returns404() throws Exception {
        when(ruleRepository.findById(TENANT, "unknown-rule"))
                .thenReturn(Optional.empty());

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:5", "unknown-rule")))
                .andExpect(status().isNotFound());
    }

    // ── 400 Validation ─────────────────────────────────────────────────────────

    @Test
    void check_missingKey_returns400() throws Exception {
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"tenant-test","ruleId":"api-default"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details").isArray());
    }

    @Test
    void check_blankTenantId_returns400() throws Exception {
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"","key":"user:1","ruleId":"api-default"}
                                """))
                .andExpect(status().isBadRequest());
    }

    // ── Admin key bypasses tenant isolation ────────────────────────────────────

    @Test
    void check_adminKeyCanQueryAnyTenant() throws Exception {
        when(ruleRepository.findById("other-tenant", RULE_ID))
                .thenReturn(Optional.of(new LimitingRule(
                        RULE_ID, "other-tenant", AlgorithmType.TOKEN_BUCKET,
                        100, 60, FailurePolicy.FAIL_OPEN)));
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("token_bucket", 99, RULE_ID, "memory", "req-3"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("other-tenant", "user:6", RULE_ID)))
                .andExpect(status().isOk());
    }

    // ── X-RateLimit-* headers ──────────────────────────────────────────────────

    @Test
    void check_allowed_hasRateLimitHeaders() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("token_bucket", 42, RULE_ID, "memory", "req-h1"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:h1", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit",     "100"))
                .andExpect(header().string("X-RateLimit-Remaining", "42"))
                .andExpect(header().exists("X-RateLimit-Reset"));
    }

    @Test
    void check_denied_hasRateLimitHeaders() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.denied("token_bucket", 5_000L, RULE_ID, "memory", "req-h2"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:h2", RULE_ID)))
                .andExpect(status().is(429))
                .andExpect(header().string("X-RateLimit-Limit",     "100"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(header().exists("X-RateLimit-Reset"))
                .andExpect(header().string("Retry-After", "5"));
    }

    // ── Abuse / boundary validation ───────────────────────────────────────────

    @Test
    void check_tokensAboveMax_returns400() throws Exception {
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"%s","key":"user:1","ruleId":"%s","tokens":1001}
                                """.formatted(TENANT, RULE_ID)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void check_tokensAtMax_isAccepted() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("token_bucket", 0, RULE_ID, "memory", "r"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"%s","key":"user:1","ruleId":"%s","tokens":1000}
                                """.formatted(TENANT, RULE_ID)))
                .andExpect(status().isOk());
    }

    @Test
    void check_tokensZero_returns400() throws Exception {
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"%s","key":"user:1","ruleId":"%s","tokens":0}
                                """.formatted(TENANT, RULE_ID)))
                .andExpect(status().isBadRequest());
    }

    // ── Retry-After precision ─────────────────────────────────────────────────

    @Test
    void retryAfter_usesCeilingDivision() throws Exception {
        // 1001 ms → ceiling → 2 s (floor division would give 1 s, under-reporting by ~1 s)
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.denied("token_bucket", 1_001L, RULE_ID, "memory", "req-ceil"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:ceil", RULE_ID)))
                .andExpect(status().is(429))
                .andExpect(header().string("Retry-After", "2"));
    }

    @Test
    void retryAfter_omittedForFailClosed() throws Exception {
        // retryAfterMs=-1 is the fail-closed sentinel — no Retry-After must be emitted
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failClosed(RULE_ID, "req-fc"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fc", RULE_ID)))
                .andExpect(status().is(429))
                .andExpect(header().doesNotExist("Retry-After"));
    }

    // ── X-RateLimit-Reset semantics per algorithm ─────────────────────────────

    @Test
    void reset_fixedWindow_snapsToWindowBoundary() throws Exception {
        // For a fixed-window rule, X-RateLimit-Reset must be the next window boundary,
        // not now+window. The boundary is always <= now+window.
        LimitingRule fixedRule = new LimitingRule(
                RULE_ID, TENANT, AlgorithmType.FIXED_WINDOW,
                100, 60, FailurePolicy.FAIL_OPEN);
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(fixedRule));
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("fixed_window", 99, RULE_ID, "memory", "req-fw"));

        long before = System.currentTimeMillis();
        var result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fw", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-RateLimit-Reset"))
                .andReturn();
        long after = System.currentTimeMillis();

        long resetEpoch = Long.parseLong(
                result.getResponse().getHeader("X-RateLimit-Reset"));
        long windowMs = 60_000L;
        // The reset must be a window boundary: (floor(t/window)+1)*window
        // It must be strictly <= now + window (never more than one full window away)
        assertTrue(resetEpoch * 1000L <= after + windowMs,
                "reset must not exceed now + windowSeconds");
        // And it must be in the future
        assertTrue(resetEpoch * 1000L > before,
                "reset must be in the future");
    }

    @Test
    void reset_tokenBucket_denied_usesRetryAfterTime() throws Exception {
        // For token/leaky bucket denied, X-RateLimit-Reset = now + retryAfterMs (most accurate)
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.denied("token_bucket", 3_000L, RULE_ID, "memory", "req-tb"));

        long before = System.currentTimeMillis();
        var result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:tb", RULE_ID)))
                .andExpect(status().is(429))
                .andReturn();
        long after = System.currentTimeMillis();

        long resetEpoch = Long.parseLong(
                result.getResponse().getHeader("X-RateLimit-Reset"));
        // resetEpoch = (nowMs + retryAfterMs) / 1000 — epoch-second precision means up to 999ms
        // truncation. Lower bound: before + retryAfterMs - 1000 (accounts for truncation).
        // Upper bound: after + retryAfterMs + 1000 (accounts for clock skew / overhead).
        assertTrue(resetEpoch * 1000L >= before + 3_000L - 1_000L,
                "reset should reflect retryAfterMs (lower bound)");
        assertTrue(resetEpoch * 1000L <= after + 3_000L + 1_000L,
                "reset should not be far in excess of retryAfterMs (upper bound)");
    }

    @Test
    void reset_tokenBucket_denied_zeroRetryAfter_usesWindowBoundary() throws Exception {
        // retryAfterMs = 0 → the condition (!allowed && retryAfterMs > 0) is false
        // → computeResetEpoch falls back to (nowMs + windowMs) / 1000 (window boundary)
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.denied("token_bucket", 0L, RULE_ID, "memory", "req-zero"));

        long before = System.currentTimeMillis();
        var result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:zero", RULE_ID)))
                .andExpect(status().is(429))
                .andReturn();
        long after = System.currentTimeMillis();

        // Reset uses window boundary: (nowMs + windowMs) / 1000, with windowMs = 60_000
        long resetEpoch = Long.parseLong(result.getResponse().getHeader("X-RateLimit-Reset"));
        assertTrue(resetEpoch * 1000L >= before + 60_000L - 1_000L,
                "reset must be at least one window ahead");
        assertTrue(resetEpoch * 1000L <= after + 60_000L + 1_000L,
                "reset must not exceed one window + clock overhead");
    }

    // ── Fail-open / fail-closed response semantics ────────────────────────────

    @Test
    void failOpen_remaining_isMinusOne_notMaxValue() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failOpen(RULE_ID, "req-fo"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fo", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(true))
                .andExpect(jsonPath("$.backend").value("fail-open"))
                .andExpect(jsonPath("$.remaining").value(-1))  // NOT Long.MAX_VALUE
                .andExpect(jsonPath("$.algorithm").value("none"));
    }

    @Test
    void failOpen_rateLimitHeaders_remainingAndReset_omitted() throws Exception {
        // X-RateLimit-Remaining / X-RateLimit-Reset are meaningless in degraded mode.
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failOpen(RULE_ID, "req-fo2"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fo2", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-RateLimit-Limit"))          // limit is always safe
                .andExpect(header().doesNotExist("X-RateLimit-Remaining")) // unknown in degraded mode
                .andExpect(header().doesNotExist("X-RateLimit-Reset"))     // meaningless in degraded mode
                .andExpect(header().doesNotExist("Retry-After"));          // allowed, no retry
    }

    @Test
    void failClosed_rateLimitHeaders_remainingAndReset_omitted() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failClosed(RULE_ID, "req-fc2"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fc2", RULE_ID)))
                .andExpect(status().is(429))
                .andExpect(jsonPath("$.backend").value("fail-closed"))
                .andExpect(jsonPath("$.remaining").value(0))
                .andExpect(header().exists("X-RateLimit-Limit"))
                .andExpect(header().doesNotExist("X-RateLimit-Remaining"))
                .andExpect(header().doesNotExist("X-RateLimit-Reset"))
                .andExpect(header().doesNotExist("Retry-After")); // retryAfterMs=-1 sentinel
    }

    // ── Degraded-mode metrics ─────────────────────────────────────────────────

    /**
     * A fail-closed decision must increment {@code ratel.backend.failures{policy=fail-closed}}.
     * This is the primary alert signal for Redis outages with safety-critical rules.
     */
    @Test
    void failClosed_incrementsBackendFailuresCounter() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failClosed(RULE_ID, "req-fc-m"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fc-m", RULE_ID)))
                .andExpect(status().is(429));

        Counter counter = registry.find(RatelMetrics.BACKEND_FAILURES)
                .tag("policy", "fail-closed").counter();
        org.junit.jupiter.api.Assertions.assertNotNull(counter,
                "ratel.backend.failures{policy=fail-closed} must be registered");
        org.junit.jupiter.api.Assertions.assertTrue(counter.count() >= 1.0,
                "counter must be incremented on fail-closed decision");
    }

    /**
     * A fail-open decision must increment {@code ratel.backend.failures{policy=fail-open}}.
     */
    @Test
    void failOpen_incrementsBackendFailuresCounter() throws Exception {
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.failOpen(RULE_ID, "req-fo-m"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:fo-m", RULE_ID)))
                .andExpect(status().isOk());

        Counter counter = registry.find(RatelMetrics.BACKEND_FAILURES)
                .tag("policy", "fail-open").counter();
        org.junit.jupiter.api.Assertions.assertNotNull(counter,
                "ratel.backend.failures{policy=fail-open} must be registered");
        org.junit.jupiter.api.Assertions.assertTrue(counter.count() >= 1.0,
                "counter must be incremented on fail-open decision");
    }

    // ── Request hardening ─────────────────────────────────────────────────────

    @Test
    void check_contentLengthAboveLimit_returns413() throws Exception {
        // Declared Content-Length > 16 KB must be rejected before any parsing.
        byte[] oversized = new byte[16_385];
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().is(413));
    }

    @Test
    void check_fieldValueExceedsJacksonStringLimit_returns400() throws Exception {
        // Jackson StreamReadConstraints caps maxStringLength at 4 096.
        // A key field with 4 097 chars must be rejected during parsing.
        String oversizedKey = "x".repeat(4_097);
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"tenantId":"%s","key":"%s","ruleId":"%s"}
                                """.formatted(TENANT, oversizedKey, RULE_ID)))
                .andExpect(status().isBadRequest());
    }

    // ── X-RateLimit-Reset — sliding window (default case) ─────────────────────

    @Test
    void reset_slidingWindow_usesWorstCaseWindowBoundary() throws Exception {
        LimitingRule slidingRule = new LimitingRule(
                RULE_ID, TENANT, AlgorithmType.SLIDING_WINDOW,
                100, 60, FailurePolicy.FAIL_OPEN);
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(slidingRule));
        when(backend.evaluate(any(), anyString(), anyInt(), anyBoolean(), anyString()))
                .thenReturn(RateDecision.allowed("sliding_window", 99, RULE_ID, "memory", "req-sw"));

        long before = System.currentTimeMillis();
        var result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:sw", RULE_ID)))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-RateLimit-Reset"))
                .andReturn();
        long after = System.currentTimeMillis();

        long resetEpoch = Long.parseLong(
                result.getResponse().getHeader("X-RateLimit-Reset"));
        long windowMs = 60_000L;
        // For SLIDING_WINDOW the reset is now + window (worst-case upper bound)
        assertTrue(resetEpoch * 1000L >= before + windowMs - 1000L,
                "sliding window reset must be approximately now + windowSeconds");
        assertTrue(resetEpoch * 1000L <= after + windowMs + 1000L,
                "sliding window reset must not exceed now + windowSeconds by a large margin");
    }

    // ── v1/health endpoint ────────────────────────────────────────────────────

    @Test
    void health_returnsStatusUp() throws Exception {
        // /v1/health requires authentication (falls under anyRequest().authenticated())
        mvc.perform(get("/v1/health").header("X-Api-Key", CHECK_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("up"));
    }

    // ── Oversized API key is rejected before resolution ───────────────────────

    @Test
    void check_oversizedApiKey_returns401() throws Exception {
        // Key longer than MAX_KEY_LENGTH is skipped by the filter → not authenticated → 401
        String oversizedKey = "x".repeat(513); // MAX_KEY_LENGTH=512, so 513 exceeds the limit
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", oversizedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(TENANT, "user:longkey", RULE_ID)))
                .andExpect(status().isUnauthorized());
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static String payload(String tenantId, String key, String ruleId) {
        return """
                {"tenantId":"%s","key":"%s","ruleId":"%s"}
                """.formatted(tenantId, key, ruleId);
    }
}
