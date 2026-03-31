package dev.ratel.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.testing.RedisAvailable;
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
 * End-to-end integration tests against the full Spring Boot application
 * backed by a real Redis instance.
 *
 * <h3>Prerequisites</h3>
 * Redis must be reachable at {@code localhost:6379} (or {@code REDIS_TEST_URI}):
 * <pre>
 *   docker run -d --rm -p 6379:6379 redis:7-alpine
 * </pre>
 * Tests are skipped automatically when Redis is unreachable — no CI failure.
 *
 * <h3>Profile</h3>
 * Uses the {@code redis-it} profile (see {@code application-redis-it.yml}),
 * which enables {@link dev.ratel.backend.redis.RedisLimiterBackend} and
 * {@link dev.ratel.backend.redis.RedisRuleRepository}. This is intentionally
 * NOT the {@code test} profile — that profile uses in-memory stubs.
 */
@RedisAvailable
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("redis-it")
class RatelIntegrationTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired ObjectMapper mapper;

    /**
     * Re-enable request-body buffering on the underlying HTTP factory.
     * {@link TestRestTemplate} sets {@code bufferRequestBody=false} by default (to support
     * large payloads), but JDK {@link java.net.HttpURLConnection} unconditionally throws
     * {@link java.net.HttpRetryException} when it receives a 401 response in streaming mode —
     * regardless of whether any auth credentials are configured. Our test payloads are tiny,
     * so buffering is safe and avoids the spurious exception.
     */
    /**
     * Replace the default JDK {@link java.net.HttpURLConnection} factory with the modern
     * {@link org.springframework.http.client.JdkClientHttpRequestFactory} (Java 11+
     * {@code java.net.http.HttpClient}). The legacy factory throws
     * {@link java.net.HttpRetryException} unconditionally when it receives a 401 in
     * "streaming mode" (non-buffered request body), even when no auth retry is needed.
     * The modern client handles 401 responses gracefully without throwing.
     */
    @org.junit.jupiter.api.BeforeAll
    static void replaceHttpFactory(@Autowired TestRestTemplate template) {
        template.getRestTemplate().setRequestFactory(
                new org.springframework.http.client.JdkClientHttpRequestFactory());
    }

    static final String ADMIN_KEY = "integration-admin-key";
    static final String CHECK_KEY = "integration-check-key";
    static final String TENANT    = "tenant-test";

    /** All rule IDs created by any test in this class — must all be cleaned up around each test. */
    private static final String[] MANAGED_RULE_IDS = {"it-rule", "new-rule"};

    @BeforeEach
    void resetRules() {
        // Delete all managed rules (ignore 404 — rule may not exist yet on first run)
        for (String ruleId : MANAGED_RULE_IDS) {
            rest.exchange(adminUri(TENANT) + "/" + ruleId,
                    HttpMethod.DELETE, jsonRequest(ADMIN_KEY, null), String.class);
        }

        // Recreate the primary test rule
        String body = """
                {"ruleId":"it-rule","algorithm":"TOKEN_BUCKET",
                "limitRequests":3,"windowSeconds":60}
                """;
        ResponseEntity<String> r = rest.exchange(
                adminUri(TENANT), HttpMethod.POST,
                jsonRequest(ADMIN_KEY, body), String.class);
        assertEquals(201, r.getStatusCode().value(),
                "rule creation failed: " + r.getBody());
    }

    // ── Security ──────────────────────────────────────────────────────────────

    @Test
    void check_noApiKey_returns401() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = rest.exchange(
                checkUri(), HttpMethod.POST,
                new HttpEntity<>(checkPayload(TENANT, "user:sec", "it-rule"), h),
                String.class);
        assertEquals(401, r.getStatusCode().value());
    }

    @Test
    void check_wrongTenant_returns403() {
        ResponseEntity<String> r = rest.exchange(
                checkUri(), HttpMethod.POST,
                jsonRequest(CHECK_KEY, checkPayload("other-tenant", "user:sec2", "it-rule")),
                String.class);
        assertEquals(403, r.getStatusCode().value());
    }

    @Test
    void adminEndpoint_checkKeyForbidden() {
        // Check-tier key IS authenticated (ROLE_CHECK) but lacks ROLE_ADMIN → 403 Forbidden
        ResponseEntity<String> r = rest.exchange(
                adminUri(TENANT), HttpMethod.GET,
                jsonRequest(CHECK_KEY, null), String.class);
        assertEquals(403, r.getStatusCode().value());
    }

    // ── Rate limiting ─────────────────────────────────────────────────────────

    @Test
    void check_allowsUpToLimitThenDenies() {
        for (int i = 0; i < 3; i++) {
            ResponseEntity<String> r = doCheck("user:rl", "it-rule");
            assertEquals(200, r.getStatusCode().value(),
                    "request " + i + " should be allowed");
        }
        ResponseEntity<String> denied = doCheck("user:rl", "it-rule");
        assertEquals(429, denied.getStatusCode().value());

        String retryAfter = denied.getHeaders().getFirst("Retry-After");
        assertNotNull(retryAfter, "Retry-After header must be present on 429");
        assertTrue(Long.parseLong(retryAfter) > 0, "Retry-After must be positive");
    }

    @Test
    void check_differentKeysAreIndependent() {
        for (int i = 0; i < 3; i++) doCheck("userA:ind", "it-rule");
        assertEquals(429, doCheck("userA:ind", "it-rule").getStatusCode().value());
        assertEquals(200, doCheck("userB:ind", "it-rule").getStatusCode().value());
    }

    // ── X-RateLimit-* headers ─────────────────────────────────────────────────

    @Test
    void check_200_hasRateLimitHeaders() {
        ResponseEntity<String> r = doCheck("user:hdr", "it-rule");
        assertEquals(200, r.getStatusCode().value());

        assertEquals("3", r.getHeaders().getFirst("X-RateLimit-Limit"));
        String remaining = r.getHeaders().getFirst("X-RateLimit-Remaining");
        assertNotNull(remaining);
        assertTrue(Long.parseLong(remaining) >= 0);
        assertNotNull(r.getHeaders().getFirst("X-RateLimit-Reset"));
    }

    @Test
    void check_429_hasRateLimitAndRetryAfterHeaders() {
        for (int i = 0; i < 3; i++) doCheck("user:hdr429", "it-rule");
        ResponseEntity<String> r = doCheck("user:hdr429", "it-rule");

        assertEquals(429, r.getStatusCode().value());
        assertEquals("3", r.getHeaders().getFirst("X-RateLimit-Limit"));
        assertEquals("0", r.getHeaders().getFirst("X-RateLimit-Remaining"));
        assertNotNull(r.getHeaders().getFirst("X-RateLimit-Reset"));
        assertNotNull(r.getHeaders().getFirst("Retry-After"));
    }

    // ── X-Request-Id propagation ──────────────────────────────────────────────

    @Test
    void check_propagatesProvidedRequestId() {
        String requestId = "test-req-id-12345";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Api-Key", CHECK_KEY);
        h.set("X-Request-Id", requestId);

        ResponseEntity<String> r = rest.exchange(
                checkUri(), HttpMethod.POST,
                new HttpEntity<>(checkPayload(TENANT, "user:rid", "it-rule"), h),
                String.class);
        assertEquals(requestId, r.getHeaders().getFirst("X-Request-Id"));
    }

    @Test
    void check_generatesRequestIdWhenAbsent() {
        ResponseEntity<String> r = doCheck("user:rid2", "it-rule");
        String rid = r.getHeaders().getFirst("X-Request-Id");
        assertNotNull(rid, "X-Request-Id must always be present in response");
        assertFalse(rid.isBlank());
    }

    // ── Admin CRUD ────────────────────────────────────────────────────────────

    @Test
    void admin_listRules_containsCreatedRule() throws Exception {
        ResponseEntity<String> r = rest.exchange(
                adminUri(TENANT), HttpMethod.GET,
                jsonRequest(ADMIN_KEY, null), String.class);

        assertEquals(200, r.getStatusCode().value());
        JsonNode body = mapper.readTree(r.getBody());
        assertTrue(body.isArray());
        boolean found = false;
        for (JsonNode rule : body) {
            if ("it-rule".equals(rule.get("ruleId").asText())) { found = true; break; }
        }
        assertTrue(found, "created rule should appear in list");
    }

    @Test
    void admin_deleteRule_returns204_thenCheckReturns404() {
        ResponseEntity<String> del = rest.exchange(
                adminUri(TENANT) + "/it-rule", HttpMethod.DELETE,
                jsonRequest(ADMIN_KEY, null), String.class);
        assertEquals(204, del.getStatusCode().value());

        ResponseEntity<String> check = doCheck("user:del", "it-rule");
        assertEquals(404, check.getStatusCode().value());
    }

    @Test
    void admin_deleteNonExistentRule_returns404() {
        ResponseEntity<String> r = rest.exchange(
                adminUri(TENANT) + "/no-such-rule", HttpMethod.DELETE,
                jsonRequest(ADMIN_KEY, null), String.class);
        assertEquals(404, r.getStatusCode().value());
    }

    @Test
    void admin_createRule_returns201WithRuleBody() throws Exception {
        String body = """
                {"ruleId":"new-rule","algorithm":"FIXED_WINDOW",
                 "limitRequests":10,"windowSeconds":30}
                """;
        ResponseEntity<String> r = rest.exchange(
                adminUri(TENANT), HttpMethod.POST,
                jsonRequest(ADMIN_KEY, body), String.class);

        assertEquals(201, r.getStatusCode().value());
        JsonNode rule = mapper.readTree(r.getBody());
        assertEquals("new-rule",     rule.get("ruleId").asText());
        assertEquals("FIXED_WINDOW", rule.get("algorithm").asText());
        assertEquals(10,             rule.get("limitRequests").asLong());
    }

    // ── Actuator health ───────────────────────────────────────────────────────

    @Test
    void actuator_health_returnsUp() throws Exception {
        ResponseEntity<String> r = rest.exchange(
                "http://localhost:" + port + "/actuator/health",
                HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class);

        assertEquals(200, r.getStatusCode().value());
        JsonNode body = mapper.readTree(r.getBody());
        assertEquals("UP", body.get("status").asText());
    }

    // ── Dry run ───────────────────────────────────────────────────────────────

    @Test
    void check_dryRun_doesNotConsumeCapacity() {
        String dryPayload = """
                {"tenantId":"%s","key":"user:dry","ruleId":"it-rule","dryRun":true}
                """.formatted(TENANT);
        for (int i = 0; i < 10; i++) {
            ResponseEntity<String> r = rest.exchange(
                    checkUri(), HttpMethod.POST,
                    jsonRequest(CHECK_KEY, dryPayload), String.class);
            assertEquals(200, r.getStatusCode().value(),
                    "dry-run call " + i + " must not consume capacity");
        }
        // Real request must still see full capacity
        assertEquals(200, doCheck("user:dry", "it-rule").getStatusCode().value());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ResponseEntity<String> doCheck(String key, String ruleId) {
        return rest.exchange(checkUri(), HttpMethod.POST,
                jsonRequest(CHECK_KEY, checkPayload(TENANT, key, ruleId)), String.class);
    }

    private static String checkPayload(String tenant, String key, String ruleId) {
        return """
                {"tenantId":"%s","key":"%s","ruleId":"%s"}
                """.formatted(tenant, key, ruleId);
    }

    private static HttpEntity<String> jsonRequest(String apiKey, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Api-Key", apiKey);
        return new HttpEntity<>(body, h);
    }

    private String adminUri(String tenantId) {
        return "http://localhost:" + port + "/v1/admin/rules/" + tenantId;
    }

    private String checkUri() {
        return "http://localhost:" + port + "/v1/check";
    }
}
