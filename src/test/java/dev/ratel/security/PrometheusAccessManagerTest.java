package dev.ratel.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Unit tests for {@link PrometheusAccessManager} — no Spring context required.
 *
 * <p>Covers all three configured modes:
 * <ul>
 *   <li>{@code INTERNAL_ONLY} — always grants access (relies on network/firewall)</li>
 *   <li>{@code AUTH_REQUIRED} — grants only to authenticated ROLE_ADMIN principals</li>
 *   <li>{@code DISABLED}      — always denies</li>
 * </ul>
 */
class PrometheusAccessManagerTest {

    private static final RequestAuthorizationContext CONTEXT =
            mock(RequestAuthorizationContext.class);

    // ── INTERNAL_ONLY ─────────────────────────────────────────────────────────

    @Test
    void internalOnly_alwaysGranted_withAuthentication() {
        var mgr = new PrometheusAccessManager("INTERNAL_ONLY");
        assertTrue(decide(mgr, adminAuth()).isGranted());
    }

    @Test
    void internalOnly_alwaysGranted_withoutAuthentication() {
        var mgr = new PrometheusAccessManager("INTERNAL_ONLY");
        assertTrue(decide(mgr, null).isGranted());
    }

    // ── DISABLED ──────────────────────────────────────────────────────────────

    @Test
    void disabled_alwaysDenied_withAdminAuth() {
        var mgr = new PrometheusAccessManager("DISABLED");
        assertFalse(decide(mgr, adminAuth()).isGranted());
    }

    @Test
    void disabled_alwaysDenied_withoutAuth() {
        var mgr = new PrometheusAccessManager("DISABLED");
        assertFalse(decide(mgr, null).isGranted());
    }

    // ── AUTH_REQUIRED ─────────────────────────────────────────────────────────

    @Test
    void authRequired_grantsAdminRole() {
        var mgr = new PrometheusAccessManager("AUTH_REQUIRED");
        assertTrue(decide(mgr, adminAuth()).isGranted());
    }

    @Test
    void authRequired_deniesMissingRole() {
        var mgr = new PrometheusAccessManager("AUTH_REQUIRED");
        var checkOnly = new TestingAuthenticationToken("key", null, "ROLE_CHECK");
        checkOnly.setAuthenticated(true);
        assertFalse(decide(mgr, checkOnly).isGranted());
    }

    @Test
    void authRequired_deniesUnauthenticated() {
        var mgr = new PrometheusAccessManager("AUTH_REQUIRED");
        assertFalse(decide(mgr, null).isGranted());
    }

    @Test
    void authRequired_deniesUnauthenticatedToken() {
        var mgr   = new PrometheusAccessManager("AUTH_REQUIRED");
        var token = new TestingAuthenticationToken("key", null, "ROLE_ADMIN");
        token.setAuthenticated(false);   // explicitly not authenticated
        assertFalse(decide(mgr, token).isGranted());
    }

    // ── Null / unknown mode → defaults to AUTH_REQUIRED ──────────────────────

    @Test
    void nullMode_defaultsToAuthRequired_grantsAdmin() {
        var mgr = new PrometheusAccessManager(null);
        assertTrue(decide(mgr, adminAuth()).isGranted());
    }

    @Test
    void nullMode_defaultsToAuthRequired_deniesNonAdmin() {
        var mgr = new PrometheusAccessManager(null);
        assertFalse(decide(mgr, null).isGranted());
    }

    @ParameterizedTest
    @ValueSource(strings = {"auth_required", "Auth_Required", "AUTH_REQUIRED"})
    void authRequired_isCaseInsensitive(String mode) {
        var mgr = new PrometheusAccessManager(mode);
        assertTrue(decide(mgr, adminAuth()).isGranted());
        assertFalse(decide(mgr, null).isGranted());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static AuthorizationDecision decide(PrometheusAccessManager mgr,
                                                 org.springframework.security.core.Authentication auth) {
        Supplier<org.springframework.security.core.Authentication> supplier =
                () -> auth;
        return mgr.check(supplier, CONTEXT);
    }

    private static TestingAuthenticationToken adminAuth() {
        var token = new TestingAuthenticationToken("admin", null, "ROLE_ADMIN");
        token.setAuthenticated(true);
        return token;
    }
}
