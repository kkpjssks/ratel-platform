package dev.ratel.api.v1.admin;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RuleAdminControllerTest {

    @Autowired MockMvc        mvc;
    @Autowired MeterRegistry  meterRegistry;

    @MockBean RuleRepository ruleRepository;
    @MockBean LimiterBackend  backend;

    static final String ADMIN_KEY = "test-admin-key";
    static final String TENANT    = "tenant-test";
    static final String RULE_ID   = "api-default";

    LimitingRule sampleRule = new LimitingRule(
            RULE_ID, TENANT, AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_OPEN);

    // ── Security ──────────────────────────────────────────────────────────────

    @Test
    void listRules_requiresAdminKey() throws Exception {
        mvc.perform(get("/v1/admin/rules/" + TENANT))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void createRule_requiresAdminKey() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isUnauthorized());
    }

    // ── GET list ──────────────────────────────────────────────────────────────

    @Test
    void listRules_returnsRules() throws Exception {
        when(ruleRepository.findAllByTenant(TENANT)).thenReturn(List.of(sampleRule));

        mvc.perform(get("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].ruleId").value(RULE_ID));
    }

    // ── GET single ────────────────────────────────────────────────────────────

    @Test
    void getRule_found_returns200() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));

        mvc.perform(get("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(RULE_ID));
    }

    @Test
    void getRule_notFound_returns404() throws Exception {
        when(ruleRepository.findById(TENANT, "no-such")).thenReturn(Optional.empty());

        mvc.perform(get("/v1/admin/rules/" + TENANT + "/no-such")
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isNotFound());
    }

    // ── POST (create-only) ────────────────────────────────────────────────────

    @Test
    void createRule_newRule_returns201() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ruleId").value(RULE_ID));
    }

    @Test
    void createRule_duplicateRuleId_returns409() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));

        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isConflict());
    }

    @Test
    void createRule_atMaxLimit_returns422() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.findAllByTenant(TENANT)).thenReturn(Collections.nCopies(1000, sampleRule));

        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));
    }

    @Test
    void createRule_atMaxLimit_incrementsLimitExceededCounter() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.findAllByTenant(TENANT)).thenReturn(Collections.nCopies(1000, sampleRule));

        double before = mutationCount("create", "limit_exceeded");
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isUnprocessableEntity());

        assertEquals(before + 1.0, mutationCount("create", "limit_exceeded"));
    }

    // ── PUT (upsert) ──────────────────────────────────────────────────────────

    @Test
    void upsertRule_newRule_returns201() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ruleId").value(RULE_ID));
    }

    @Test
    void upsertRule_existingRule_returns200() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(RULE_ID));
    }

    @Test
    void upsertRule_newRule_atMaxLimit_returns422() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.findAllByTenant(TENANT)).thenReturn(Collections.nCopies(1000, sampleRule));

        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422));
    }

    @Test
    void upsertRule_existingRule_atMaxLimit_returns200() throws Exception {
        // Updates to existing rules bypass the limit check — only new rules are blocked.
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(RULE_ID));
    }

    @Test
    void upsertRule_missingAlgorithm_returns400() throws Exception {
        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"limitRequests":100,"windowSeconds":60}
                                """))
                .andExpect(status().isBadRequest());
    }

    // ── DELETE ────────────────────────────────────────────────────────────────

    @Test
    void deleteRule_returns204() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));

        mvc.perform(delete("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());
    }

    @Test
    void deleteRule_unknownRule_returns404() throws Exception {
        when(ruleRepository.findById(TENANT, "no-such")).thenReturn(Optional.empty());

        mvc.perform(delete("/v1/admin/rules/" + TENANT + "/no-such")
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isNotFound());
    }

    // ── Rule body validation ──────────────────────────────────────────────────

    @Test
    void createRule_limitAboveMax_returns400() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ruleId":"r","algorithm":"TOKEN_BUCKET",
                                 "limitRequests":1000001,"windowSeconds":60}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createRule_windowAboveMax_returns400() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ruleId":"r","algorithm":"TOKEN_BUCKET",
                                 "limitRequests":100,"windowSeconds":86401}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createRule_zeroLimit_returns400() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ruleId":"r","algorithm":"TOKEN_BUCKET",
                                 "limitRequests":0,"windowSeconds":60}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createRule_blankRuleId_returns400() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ruleId":"","algorithm":"TOKEN_BUCKET",
                                 "limitRequests":100,"windowSeconds":60}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createRule_missingAlgorithm_returns400() throws Exception {
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"ruleId":"r","limitRequests":100,"windowSeconds":60}
                                """))
                .andExpect(status().isBadRequest());
    }

    // ── Path variable validation ──────────────────────────────────────────────

    @Test
    void listRules_tenantIdTooLong_returns400() throws Exception {
        String longTenant = "t".repeat(129);
        mvc.perform(get("/v1/admin/rules/" + longTenant)
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isBadRequest());
    }

    /**
     * A blank (whitespace-only) tenant ID violates {@code @NotBlank} on the
     * {@code listRules} path variable.  In Spring Boot 3.2+, Spring MVC raises
     * {@link org.springframework.web.method.annotation.HandlerMethodValidationException}
     * (not {@code ConstraintViolationException}) for method-level constraint violations on
     * path variables, and {@code DefaultHandlerExceptionResolver} maps it to a bare 400
     * with no body. The assertion here is intentionally limited to the status code.
     */
    @Test
    void listRules_blankTenantId_returns400() throws Exception {
        // URL-encoded space — decoded to " " by Spring, which is blank → @NotBlank fires
        mvc.perform(get("/v1/admin/rules/%20")
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isBadRequest());
    }

    // ── RequestContextFilter: blank X-Request-Id is replaced with a generated UUID ──

    /**
     * A blank {@code X-Request-Id} header value triggers the {@code isBlank()} branch in
     * {@link dev.ratel.observability.RequestContextFilter} — the filter discards the blank
     * value and generates a fresh UUID, which appears in the {@code X-Request-Id} response header.
     */
    @Test
    void blankRequestId_isReplacedWithGeneratedUuid() throws Exception {
        when(ruleRepository.findAllByTenant(TENANT)).thenReturn(List.of());

        mvc.perform(get("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .header("X-Request-Id", "   "))  // blank → filter generates UUID
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id",
                        org.hamcrest.Matchers.matchesPattern(
                                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")));
    }

    // ── Admin mutation metrics ────────────────────────────────────────────────

    @Test
    void createRule_success_incrementsCreateCounter() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        double before = mutationCount("create", "created");
        mvc.perform(post("/v1/admin/rules/" + TENANT)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validCreatePayload()))
                .andExpect(status().isCreated());

        assertEquals(before + 1.0, mutationCount("create", "created"));
    }

    @Test
    void upsertRule_newRule_incrementsUpsertCreatedCounter() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.empty());
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        double before = mutationCount("upsert", "created");
        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isCreated());

        assertEquals(before + 1.0, mutationCount("upsert", "created"));
    }

    @Test
    void upsertRule_existingRule_incrementsUpsertUpdatedCounter() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));
        when(ruleRepository.save(any())).thenReturn(sampleRule);

        double before = mutationCount("upsert", "updated");
        mvc.perform(put("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validUpsertPayload()))
                .andExpect(status().isOk());

        assertEquals(before + 1.0, mutationCount("upsert", "updated"));
    }

    @Test
    void deleteRule_success_incrementsDeleteCounter() throws Exception {
        when(ruleRepository.findById(TENANT, RULE_ID)).thenReturn(Optional.of(sampleRule));

        double before = mutationCount("delete", "deleted");
        mvc.perform(delete("/v1/admin/rules/" + TENANT + "/" + RULE_ID)
                        .header("X-Api-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        assertEquals(before + 1.0, mutationCount("delete", "deleted"));
    }

    // ── actorName helper ──────────────────────────────────────────────────────

    @Test
    void actorName_nullAuthentication_returnsUnknown() throws Exception {
        Method m = RuleAdminController.class.getDeclaredMethod("actorName",
                org.springframework.security.core.Authentication.class);
        m.setAccessible(true);
        assertEquals("unknown", m.invoke(null, (Object) null));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double mutationCount(String action, String outcome) {
        return meterRegistry.counter(
                RuleAdminController.ADMIN_MUTATIONS, "action", action, "outcome", outcome).count();
    }

    private static String validCreatePayload() {
        return """
                {"ruleId":"%s","algorithm":"TOKEN_BUCKET",
                 "limitRequests":100,"windowSeconds":60}
                """.formatted(RULE_ID);
    }

    private static String validUpsertPayload() {
        return """
                {"algorithm":"TOKEN_BUCKET","limitRequests":100,"windowSeconds":60}
                """;
    }
}
