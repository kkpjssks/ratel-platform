package dev.ratel.coverage;

import dev.ratel.api.dto.CreateRuleRequest;
import dev.ratel.api.dto.UpsertRuleRequest;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimiterStats;
import dev.ratel.domain.TenantContext;
import dev.ratel.security.ApiKeyAuthentication;
import dev.ratel.util.SystemClock;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers miscellaneous small gaps that are not naturally exercised by the
 * main test suite:
 * <ul>
 *   <li>{@link SystemClock} — deprecated singleton not used in production paths</li>
 *   <li>{@link dev.ratel.domain.LimiterStats} — domain record never instantiated by tests
 *       (algorithms use {@code dev.ratel.algorithm.LimiterStats})</li>
 *   <li>{@link ApiKeyAuthentication} — factory + Spring Security accessors</li>
 *   <li>{@link CreateRuleRequest#effectiveFailurePolicy()} — null and non-null branches</li>
 *   <li>{@link UpsertRuleRequest#effectiveFailurePolicy()} — null and non-null branches</li>
 * </ul>
 */
class CoverageGapTest {

    // ── SystemClock ───────────────────────────────────────────────────────────

    @Test
    void systemClock_nowNanos_returnsPositiveValue() {
        long t = SystemClock.INSTANCE.nowNanos();
        assertTrue(t > 0, "SystemClock.nowNanos() must return a positive value");
    }

    // ── domain.LimiterStats ───────────────────────────────────────────────────

    @Test
    void domainLimiterStats_allFieldsAccessible() {
        var stats = new LimiterStats("token_bucket", 5L, 100L, 80L, 20L);
        assertEquals("token_bucket", stats.algorithm());
        assertEquals(5L,             stats.activeKeys());
        assertEquals(100L,           stats.totalRequests());
        assertEquals(80L,            stats.allowedRequests());
        assertEquals(20L,            stats.deniedRequests());
    }

    // ── ApiKeyAuthentication ──────────────────────────────────────────────────

    @Test
    void apiKeyAuthentication_factory_populatesAuthorities() {
        var ctx = new TenantContext("tenant1", "****key1", Set.of("ROLE_CHECK"));
        var auth = ApiKeyAuthentication.of(ctx);

        assertTrue(auth.isAuthenticated(), "must be authenticated after construction");
        assertNull(auth.getCredentials(),  "credentials must always be null (no password)");
        assertEquals("tenant1", auth.getPrincipal(), "principal must be tenantId");
        assertEquals(ctx, auth.getTenantContext(), "context must be preserved");
    }

    @Test
    void apiKeyAuthentication_adminRoles_includesAdminAndCheck() {
        var ctx = new TenantContext("__admin__", "admin", Set.of("ROLE_ADMIN", "ROLE_CHECK"));
        var auth = ApiKeyAuthentication.of(ctx);

        var authorityNames = auth.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .toList();
        assertTrue(authorityNames.contains("ROLE_ADMIN"), "admin context must have ROLE_ADMIN");
        assertTrue(authorityNames.contains("ROLE_CHECK"), "admin context must have ROLE_CHECK");
    }

    // ── CreateRuleRequest.effectiveFailurePolicy ──────────────────────────────

    @Test
    void createRuleRequest_effectiveFailurePolicy_null_defaultsToFAIL_OPEN() {
        var req = new CreateRuleRequest("rule1", AlgorithmType.TOKEN_BUCKET, 100, 60, null);
        assertEquals(FailurePolicy.FAIL_OPEN, req.effectiveFailurePolicy());
    }

    @Test
    void createRuleRequest_effectiveFailurePolicy_nonNull_returnsConfiguredValue() {
        var req = new CreateRuleRequest("rule1", AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_CLOSED);
        assertEquals(FailurePolicy.FAIL_CLOSED, req.effectiveFailurePolicy());
    }

    // ── UpsertRuleRequest.effectiveFailurePolicy ──────────────────────────────

    @Test
    void upsertRuleRequest_effectiveFailurePolicy_null_defaultsToFAIL_OPEN() {
        var req = new UpsertRuleRequest(AlgorithmType.SLIDING_WINDOW, 50, 30, null);
        assertEquals(FailurePolicy.FAIL_OPEN, req.effectiveFailurePolicy());
    }

    @Test
    void upsertRuleRequest_effectiveFailurePolicy_nonNull_returnsConfiguredValue() {
        var req = new UpsertRuleRequest(AlgorithmType.SLIDING_WINDOW, 50, 30, FailurePolicy.FAIL_CLOSED);
        assertEquals(FailurePolicy.FAIL_CLOSED, req.effectiveFailurePolicy());
    }
}
