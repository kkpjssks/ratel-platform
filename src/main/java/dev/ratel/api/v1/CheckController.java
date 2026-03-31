package dev.ratel.api.v1;

import dev.ratel.api.dto.CheckRequest;
import dev.ratel.api.dto.CheckResponse;
import dev.ratel.api.error.ApiError;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RateDecision;
import dev.ratel.domain.RuleRepository;
import dev.ratel.observability.RatelMetrics;
import dev.ratel.security.ApiKeyAuthentication;
import dev.ratel.observability.RequestContextFilter;
import io.micrometer.core.instrument.Timer;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Rate-limit check endpoint.
 *
 * <pre>
 *   POST /v1/check
 *   X-Api-Key: &lt;check-key&gt;
 *
 *   200 → allowed
 *   429 → rate limited  (Retry-After header in seconds)
 *   400 → validation failure
 *   401 → missing/invalid API key
 *   403 → key not authorised for this tenant
 *   404 → rule not found
 * </pre>
 */
@RestController
@RequestMapping("/v1")
public class CheckController {

    private static final Logger log = LoggerFactory.getLogger(CheckController.class);

    private final LimiterBackend backend;
    private final RuleRepository rules;
    private final RatelMetrics   metrics;

    public CheckController(LimiterBackend backend, RuleRepository rules, RatelMetrics metrics) {
        this.backend = backend;
        this.rules   = rules;
        this.metrics = metrics;
    }

    @PostMapping("/check")
    public ResponseEntity<?> check(
            @Valid @RequestBody CheckRequest req,
            Authentication authentication) {

        // RequestContextFilter guarantees MDC_REQUEST_ID is always set (CRLF-stripped, truncated).
        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);
        MDC.put("tenant", req.tenantId());
        MDC.put("rule",   req.ruleId());

        // Tenant isolation: check-tier keys are bound to a single tenant.
        // Admin keys (ROLE_ADMIN) may query any tenant.
        if (authentication instanceof ApiKeyAuthentication apiAuth) {
            var ctx = apiAuth.getTenantContext();
            if (!ctx.roles().contains("ROLE_ADMIN")
                    && !ctx.tenantId().equals(req.tenantId())) {
                return ResponseEntity.status(403)
                        .body(ApiError.of(403, "Forbidden",
                                "API key is not authorised for tenant: " + req.tenantId(),
                                requestId));
            }
        }

        var rule = rules.findById(req.tenantId(), req.ruleId()).orElse(null);
        if (rule == null) {
            return ResponseEntity.status(404)
                    .body(ApiError.of(404, "Not Found",
                            "No rule found: " + req.ruleId(), requestId));
        }

        Timer.Sample sample = metrics.startTimer();
        var decision = backend.evaluate(rule, req.key(),
                req.effectiveTokens(), req.isDryRun(), requestId);
        metrics.recordCheckResult(sample, decision, req.tenantId(), req.ruleId());

        log.debug("check result: allowed={} algorithm={} remaining={} backend={}",
                decision.allowed(), decision.algorithm(),
                decision.remaining(), decision.backend());

        var response = CheckResponse.from(decision);

        boolean degraded = decision.backend().startsWith("fail-");
        var builder = ResponseEntity.status(decision.allowed() ? 200 : 429)
                .header("X-RateLimit-Limit", String.valueOf(rule.limitRequests()));

        if (!degraded) {
            // Only emit capacity headers when a real backend produced the decision.
            // In degraded mode (fail-open/fail-closed) remaining and reset are meaningless.
            long nowMs    = System.currentTimeMillis();
            long windowMs = rule.windowSeconds() * 1000L;
            long resetEpochSec = computeResetEpochSec(rule, decision, nowMs, windowMs);
            builder = builder
                    .header("X-RateLimit-Remaining", String.valueOf(Math.max(0, decision.remaining())))
                    .header("X-RateLimit-Reset",     String.valueOf(resetEpochSec));
        }

        if (!decision.allowed() && decision.retryAfterMs() >= 0) {
            // Ceiling division — never under-reports the wait. retryAfterMs=-1 (fail-closed
            // sentinel) is excluded: we cannot give meaningful retry guidance for internal errors.
            long retryAfterSecs = Math.max(1L, (decision.retryAfterMs() + 999L) / 1000L);
            builder = builder.header("Retry-After", String.valueOf(retryAfterSecs));
        }

        return builder.body(response);
    }

    /**
     * Computes {@code X-RateLimit-Reset} (Unix epoch seconds) with algorithm-appropriate semantics.
     *
     * <ul>
     *   <li><b>FIXED_WINDOW</b> — snaps to the actual window boundary
     *       ({@code floor(now/window)+1} windows from epoch), not {@code now + window}.</li>
     *   <li><b>TOKEN_BUCKET / LEAKY_BUCKET (denied)</b> — {@code now + retryAfterMs} gives the
     *       precise moment tokens will be available again. For allowed responses the bucket has
     *       no discrete reset, so {@code now + window} is used as a conservative upper bound.</li>
     *   <li><b>SLIDING_WINDOW</b> — the window shifts continuously; {@code now + window} is
     *       the worst-case upper bound and is the only safe option without per-request timestamps.</li>
     * </ul>
     */
    private static long computeResetEpochSec(LimitingRule rule, RateDecision decision,
                                              long nowMs, long windowMs) {
        return switch (rule.algorithm()) {
            case FIXED_WINDOW ->
                    // Actual boundary: the next window starts at the next multiple of windowMs.
                    ((nowMs / windowMs) + 1L) * windowMs / 1000L;
            case TOKEN_BUCKET, LEAKY_BUCKET ->
                    // When denied, retryAfterMs is the precise "ready again" time.
                    // When allowed, there is no discrete reset — use worst-case window boundary.
                    (!decision.allowed() && decision.retryAfterMs() > 0)
                            ? (nowMs + decision.retryAfterMs()) / 1000L
                            : (nowMs + windowMs) / 1000L;
            default ->
                    // SLIDING_WINDOW: continuously shifting — one full window is the upper bound.
                    (nowMs + windowMs) / 1000L;
        };
    }
}
