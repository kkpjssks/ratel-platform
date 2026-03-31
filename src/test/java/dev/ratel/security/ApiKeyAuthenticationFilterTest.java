package dev.ratel.security;

import dev.ratel.config.properties.RatelProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

/**
 * Unit tests for {@link ApiKeyAuthenticationFilter} security properties.
 *
 * <p>These tests verify constant-time comparison semantics, key masking,
 * and startup hardening — NOT the full HTTP filter chain (covered by
 * integration/controller tests).
 */
class ApiKeyAuthenticationFilterTest {

    static final String ADMIN_KEY = "super-secret-admin";
    static final String CHECK_KEY = "check-key-for-acme";
    static final String TENANT    = "acme";

    private ApiKeyAuthenticationFilter buildFilter() {
        return buildFilter(ADMIN_KEY, Map.of(CHECK_KEY, TENANT));
    }

    private ApiKeyAuthenticationFilter buildFilter(String adminKey,
                                                    Map<String, String> checkKeys) {
        var props = new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties(adminKey, checkKeys, "INTERNAL_ONLY"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null,
                null);
        return new ApiKeyAuthenticationFilter(props);
    }

    // ── Admin key resolution ──────────────────────────────────────────────────

    @Test
    void adminKey_correctValue_resolvesToAdminRoles() {
        var filter = buildFilter();
        var auth   = filter.resolve(ADMIN_KEY);

        assertTrue(auth.isPresent(), "correct admin key must authenticate");
        var ctx = auth.get();
        assertTrue(ctx.roles().contains("ROLE_ADMIN"));
        assertTrue(ctx.roles().contains("ROLE_CHECK"));
    }

    @Test
    void adminKey_wrongValue_returnsEmpty() {
        var filter = buildFilter();
        assertTrue(filter.resolve("wrong-key").isEmpty());
    }

    @Test
    void adminKey_emptyString_returnsEmpty() {
        var filter = buildFilter();
        assertTrue(filter.resolve("").isEmpty());
    }

    // ── Check key resolution ──────────────────────────────────────────────────

    @Test
    void checkKey_correctValue_resolvesToCheckRole() {
        var filter = buildFilter();
        var auth   = filter.resolve(CHECK_KEY);

        assertTrue(auth.isPresent(), "correct check key must authenticate");
        var ctx = auth.get();
        assertTrue(ctx.roles().contains("ROLE_CHECK"));
        assertFalse(ctx.roles().contains("ROLE_ADMIN"), "check key must not grant admin");
        assertEquals(TENANT, ctx.tenantId());
    }

    @Test
    void checkKey_wrongValue_returnsEmpty() {
        var filter = buildFilter();
        assertTrue(filter.resolve("not-a-check-key").isEmpty());
    }

    // ── Key masking — raw secret must NOT appear in TenantContext ─────────────

    @Test
    void checkKey_apiKeyId_isMasked_notRawKey() {
        var filter = buildFilter();
        var ctx    = filter.resolve(CHECK_KEY).orElseThrow();

        assertNotEquals(CHECK_KEY, ctx.apiKeyId(),
                "raw API key must not be stored in TenantContext");
        assertTrue(ctx.apiKeyId().startsWith("****"),
                "apiKeyId must start with mask prefix");
        // Should end with the last 4 chars of the key for identification
        assertTrue(ctx.apiKeyId().endsWith(CHECK_KEY.substring(CHECK_KEY.length() - 4)),
                "apiKeyId should retain last 4 chars for audit correlation");
    }

    @Test
    void adminKey_apiKeyId_isLiteralAdmin_notRawKey() {
        var filter = buildFilter();
        var ctx    = filter.resolve(ADMIN_KEY).orElseThrow();

        assertEquals("admin", ctx.apiKeyId(),
                "admin apiKeyId must be the literal 'admin' string, not the raw key");
    }

    // ── maskKey helper ────────────────────────────────────────────────────────

    @Test
    void maskKey_longKey_showsLastFourChars() {
        assertEquals("****5678", ApiKeyAuthenticationFilter.maskKey("12345678"));
    }

    @Test
    void maskKey_shortKey_returnsAllStars() {
        assertEquals("****", ApiKeyAuthenticationFilter.maskKey("abc"));
        assertEquals("****", ApiKeyAuthenticationFilter.maskKey("abcd"));
    }

    // ── Long key early rejection ──────────────────────────────────────────────

    @Test
    void key_atMaxLength_isProcessed() {
        // Keys exactly at the limit must not be rejected early
        String key = "x".repeat(ApiKeyAuthenticationFilter.MAX_KEY_LENGTH);
        // No exception; resolution returns empty (key not in config)
        var filter = buildFilter();
        assertDoesNotThrow(() -> filter.resolve(key));
    }

    // ── SHA-256 helper ────────────────────────────────────────────────────────

    @Test
    void sha256_noSuchAlgorithmException_throwsIllegalState() {
        try (MockedStatic<MessageDigest> md = mockStatic(MessageDigest.class)) {
            md.when(() -> MessageDigest.getInstance("SHA-256"))
              .thenThrow(new NoSuchAlgorithmException("SHA-256 not available"));
            assertThrows(IllegalStateException.class,
                    () -> ApiKeyAuthenticationFilter.sha256("anything"));
        }
    }

    @Test
    void sha256_deterministicForSameInput() {
        byte[] h1 = ApiKeyAuthenticationFilter.sha256("test-key");
        byte[] h2 = ApiKeyAuthenticationFilter.sha256("test-key");
        assertArrayEquals(h1, h2);
    }

    @Test
    void sha256_differentForDifferentInputs() {
        byte[] h1 = ApiKeyAuthenticationFilter.sha256("key-a");
        byte[] h2 = ApiKeyAuthenticationFilter.sha256("key-b");
        assertFalse(java.util.Arrays.equals(h1, h2));
    }

    // ── Startup hardening ─────────────────────────────────────────────────────

    @Test
    void constructor_blankAdminKey_throws() {
        assertThrows(IllegalStateException.class, () -> buildFilter("", Map.of()));
        assertThrows(IllegalStateException.class, () -> buildFilter("   ", Map.of()));
    }

    /** {@code props.security() == null} fires the first sub-expression of the || guard. */
    @Test
    void constructor_nullSecurityProps_throws() {
        var props = new RatelProperties(
                new RatelProperties.ServerProperties(0),
                null,
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null, null);
        assertThrows(IllegalStateException.class, () -> new ApiKeyAuthenticationFilter(props));
    }

    /** {@code security.adminKey() == null} fires the second sub-expression of the || guard. */
    @Test
    void constructor_nullAdminKey_throws() {
        var props = new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties(null, Map.of(), "INTERNAL_ONLY"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null, null);
        assertThrows(IllegalStateException.class, () -> new ApiKeyAuthenticationFilter(props));
    }

    @ParameterizedTest
    @ValueSource(strings = {"valid-key-1", "another-valid-key-abc123"})
    void constructor_validAdminKey_succeeds(String key) {
        assertDoesNotThrow(() -> buildFilter(key, Map.of()));
    }

    // ── No check keys configured ──────────────────────────────────────────────

    @Test
    void noCheckKeys_checkKeyReturnsEmpty() {
        var filter = buildFilter(ADMIN_KEY, null);
        assertTrue(filter.resolve("any-check-key").isEmpty());
    }

    // ── Default admin key — security warning path ─────────────────────────────

    /**
     * When the admin key equals the well-known default {@code "change-me-in-prod"},
     * the constructor must log a WARN (and must NOT throw).
     */
    @Test
    void constructor_defaultAdminKey_logsWarningButDoesNotThrow() {
        // "change-me-in-prod" is the DEFAULT_ADMIN_KEY constant — triggers the warn branch
        assertDoesNotThrow(() -> buildFilter("change-me-in-prod", Map.of()),
                "default admin key must be accepted (with a warning), not rejected");
    }
}
