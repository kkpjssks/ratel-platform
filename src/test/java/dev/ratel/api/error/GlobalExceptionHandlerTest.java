package dev.ratel.api.error;

import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.RuleRepository;
import dev.ratel.observability.RequestContextFilter;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies that {@link GlobalExceptionHandler} and {@link dev.ratel.security.SecurityConfig}
 * always use the sanitized request ID from MDC — never raw request header content.
 *
 * <h3>Security model (RequestContextFilter-first)</h3>
 * <ol>
 *   <li>{@link RequestContextFilter} runs at order -101, BEFORE Spring Security (-100).
 *       It reads {@code X-Request-Id}, strips CRLF/control chars, truncates to 128 chars,
 *       sets it in MDC, and sets the sanitized value in the response header.</li>
 *   <li>All downstream error handlers ({@link GlobalExceptionHandler} for controller
 *       errors, {@code SecurityConfig.writeError} for auth failures) read only from
 *       MDC — the sanitized value is always what appears in error response bodies and
 *       the {@code X-Request-Id} response header.</li>
 *   <li>Spring Security's {@code StrictHttpFirewall} is a separate, complementary defence:
 *       it rejects requests with control characters in header values. This is defence-in-depth;
 *       the primary sanitization guarantee comes from step 1.</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class GlobalExceptionHandlerTest {

    @Autowired MockMvc mvc;

    // Mocked so the Spring context starts without a real Redis connection
    @MockBean LimiterBackend  backend;
    @MockBean RuleRepository  ruleRepository;

    static final String CHECK_KEY = "test-check-key";
    static final String TENANT    = "tenant-test";

    // Minimal payload that fails @Valid (missing required fields) → 400 via GlobalExceptionHandler
    static final String EMPTY_PAYLOAD = "{}";

    // ── Layer 1: RequestContextFilter sanitizes CRLF before any downstream code ──

    /**
     * A crafted {@code X-Request-Id} header containing CR+LF is sanitized by
     * {@link RequestContextFilter} before anything else sees it. The stripped value —
     * not the raw injection attempt — is what appears in every response body and header.
     *
     * <p>RequestContextFilter runs at order -101 (before Spring Security at -100), so
     * CRLF stripping happens first. This is the primary defence against log/header
     * injection via a crafted {@code X-Request-Id}. Spring Security's
     * {@code StrictHttpFirewall} provides additional defence-in-depth for other header
     * attack vectors but is not relied upon for this specific sanitization guarantee.
     */
    @Test
    void crlfInRequestIdHeader_sanitizedBeforeReachingResponse() throws Exception {
        // The injected value is "id\r\nevil-header: injected".
        // After stripping \r and \n it becomes "idevil-header: injected".
        MvcResult result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, "id\r\nevil-header: injected")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andReturn();

        // Whatever the final HTTP status, the response X-Request-Id header must never
        // contain raw CR or LF — only the stripped value.
        String responseHeader = result.getResponse()
                .getHeader(RequestContextFilter.REQUEST_ID_HEADER);
        assertThat(responseHeader).isNotNull();
        assertThat(responseHeader).doesNotContain("\r").doesNotContain("\n");
        assertThat(responseHeader).isEqualTo("idevil-header: injected");

        // The body requestId (if present) must also be the sanitized value.
        String body = result.getResponse().getContentAsString();
        if (body.contains("\"requestId\"")) {
            assertThat(body).doesNotContain("\\r").doesNotContain("\\n");
            assertThat(body).contains("\"requestId\":\"idevil-header: injected\"");
        }
    }

    // ── Layer 2: RequestContextFilter sanitizes and MDC is the sole source ─────

    /**
     * A valid {@code X-Request-Id} header value is echoed verbatim in the error
     * response body via MDC — proving the MDC path is exercised.
     */
    @Test
    void validRequestId_echoedInErrorResponseBody() throws Exception {
        String id = "my-correlation-id-123";

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value(id));
    }

    /**
     * The response body {@code requestId} and the echoed {@code X-Request-Id} response
     * header must be identical — both must originate from MDC, not from independent
     * re-reads of the request header.
     */
    @Test
    void requestId_responseBodyAndResponseHeader_match() throws Exception {
        String id = "correlation-abc-456";

        MvcResult result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andReturn();

        String responseHeader = result.getResponse().getHeader(RequestContextFilter.REQUEST_ID_HEADER);
        String body = result.getResponse().getContentAsString();

        assertThat(responseHeader).isEqualTo(id);
        assertThat(body).contains("\"requestId\":\"" + id + "\"");
    }

    /**
     * An oversized {@code X-Request-Id} is truncated to
     * {@link RequestContextFilter#MAX_REQUEST_ID_LENGTH} (128) chars by the filter.
     * The truncated value — not the full original — must appear in the error response.
     */
    @Test
    void oversizedRequestId_truncatedValueUsedInResponse() throws Exception {
        String longId   = "a".repeat(200);
        String expected = "a".repeat(128); // RequestContextFilter.MAX_REQUEST_ID_LENGTH

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, longId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value(expected));
    }

    /**
     * When no {@code X-Request-Id} header is sent, the handler generates a UUID
     * and includes it in the error response body.
     */
    @Test
    void missingRequestId_uuidGeneratedAndIncludedInResponse() throws Exception {
        MvcResult result = mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("\"requestId\":");
        // The UUID placeholder must be a non-null, non-empty string
        assertThat(body).doesNotContain("\"requestId\":null");
        assertThat(body).doesNotContain("\"requestId\":\"\"");
    }

    /**
     * MDC is cleared after every request by {@link RequestContextFilter}.
     * The request ID from one request must never bleed into the next request.
     */
    @Test
    void mdcClearedBetweenRequests_noRequestIdBleed() throws Exception {
        String firstId = "first-request-xyz";

        // First request establishes an ID
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, firstId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value(firstId));

        // MDC must be clear in the test thread between requests
        assertThat(MDC.get(RequestContextFilter.MDC_REQUEST_ID)).isNull();

        // Second request with a different ID must NOT carry the first ID
        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, "second-request-abc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value("second-request-abc"));
    }

    // ── Auth failure request-id consistency (SecurityConfig.writeError path) ──

    /**
     * A 401 response (no API key) must include the {@code X-Request-Id} response
     * header so callers can correlate the rejection with their own logs.
     */
    @Test
    void authFailure_401_requestIdPresentInHeader() throws Exception {
        String id = "trace-401-header-id";

        MvcResult result = mvc.perform(post("/v1/check")
                        // No X-Api-Key header → 401 Unauthorized
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertThat(result.getResponse().getHeader(RequestContextFilter.REQUEST_ID_HEADER))
                .isEqualTo(id);
    }

    /**
     * A 401 response body {@code requestId} must equal the {@code X-Request-Id}
     * response header — both come from MDC so they must always match.
     */
    @Test
    void authFailure_401_bodyRequestId_matchesResponseHeader() throws Exception {
        String id = "trace-401-match-id";

        MvcResult result = mvc.perform(post("/v1/check")
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isUnauthorized())
                .andReturn();

        String header = result.getResponse().getHeader(RequestContextFilter.REQUEST_ID_HEADER);
        String body   = result.getResponse().getContentAsString();
        assertThat(header).isEqualTo(id);
        assertThat(body).contains("\"requestId\":\"" + id + "\"");
    }

    /**
     * A 403 response (check key lacks ROLE_ADMIN) body {@code requestId} must equal
     * the {@code X-Request-Id} response header.
     */
    @Test
    void authFailure_403_bodyRequestId_matchesResponseHeader() throws Exception {
        String id = "trace-403-match-id";
        // test-check-key has ROLE_CHECK; /v1/admin/** requires ROLE_ADMIN → 403
        MvcResult result = mvc.perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .get("/v1/admin/rules/tenant-test")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id))
                .andExpect(status().isForbidden())
                .andReturn();

        String header = result.getResponse().getHeader(RequestContextFilter.REQUEST_ID_HEADER);
        String body   = result.getResponse().getContentAsString();
        assertThat(header).isEqualTo(id);
        assertThat(body).contains("\"requestId\":\"" + id + "\"");
    }

    /**
     * When no {@code X-Request-Id} is sent, a 401 response still carries the
     * generated UUID in both header and body (no null / empty requestId).
     */
    @Test
    void authFailure_401_noInboundRequestId_uuidGeneratedAndConsistent() throws Exception {
        MvcResult result = mvc.perform(post("/v1/check")
                        // No X-Api-Key, no X-Request-Id
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isUnauthorized())
                .andReturn();

        String header = result.getResponse().getHeader(RequestContextFilter.REQUEST_ID_HEADER);
        String body   = result.getResponse().getContentAsString();

        assertThat(header).isNotBlank();
        assertThat(body).contains("\"requestId\":\"" + header + "\"");
    }

    // ── Unexpected exception → 500 ────────────────────────────────────────────

    /**
     * An unhandled {@link RuntimeException} thrown from a controller method must be
     * caught by {@link GlobalExceptionHandler#handleUnexpected} and returned as a
     * well-formed {@code 500 Internal Server Error} JSON body with a {@code requestId}.
     */
    @Test
    void unexpectedException_returns500WithRequestId() throws Exception {
        String id = "unexpected-err-id";
        LimitingRule rule = new LimitingRule(
                "api-default", TENANT, AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_OPEN);

        when(ruleRepository.findById(anyString(), anyString()))
                .thenReturn(Optional.of(rule));
        when(backend.evaluate(
                org.mockito.ArgumentMatchers.any(),
                anyString(),
                org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyBoolean(),
                anyString()))
                .thenThrow(new RuntimeException("simulated unexpected error"));

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"" + TENANT + "\",\"key\":\"user:x\",\"ruleId\":\"api-default\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.requestId").value(id));
    }

    // ── Error response shape consistency ──────────────────────────────────────

    /**
     * A malformed body (non-JSON bytes) triggers {@code HttpMessageNotReadableException} →
     * {@link GlobalExceptionHandler#handleUnreadableBody} — response must include requestId.
     */
    @Test
    void malformedBody_returns400WithRequestId() throws Exception {
        String id = "malformed-body-id";

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("NOT_JSON"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value(id))
                .andExpect(jsonPath("$.status").value(400));
    }

    /**
     * A valid-but-failing-validation body triggers {@code MethodArgumentNotValidException} →
     * {@link GlobalExceptionHandler#handleValidation} — response must include requestId and details.
     */
    @Test
    void validationFailure_returns400WithRequestIdAndDetails() throws Exception {
        String id = "validation-err-id";

        mvc.perform(post("/v1/check")
                        .header("X-Api-Key", CHECK_KEY)
                        .header(RequestContextFilter.REQUEST_ID_HEADER, id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(EMPTY_PAYLOAD))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").value(id))
                .andExpect(jsonPath("$.details").isArray());
    }

    // ── requestId() null fallback — called outside normal request scope ────────

    /**
     * When {@link GlobalExceptionHandler#handleUnexpected} is called without an active
     * request context (MDC empty), {@code requestId()} must fall back to a generated UUID.
     *
     * <p>This covers the {@code id == null ? UUID.randomUUID().toString() : id} branch in
     * {@code requestId()} — the branch that fires when {@link RequestContextFilter} has not
     * run (e.g., exceptions thrown during container startup or in bare unit test contexts).
     */
    @Test
    void handleUnexpected_withEmptyMdc_usesUuidFallback() {
        // Ensure MDC is empty so requestId() falls through to the UUID fallback
        org.slf4j.MDC.clear();

        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        org.springframework.http.ResponseEntity<ApiError> response =
                handler.handleUnexpected(new RuntimeException("direct call outside request scope"));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().requestId()).isNotBlank();
        // The fallback value must be a valid UUID (not a fixed string)
        assertThat(response.getBody().requestId()).matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }
}
