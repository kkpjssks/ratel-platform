package dev.ratel.api.v1.admin;

import dev.ratel.api.dto.CreateRuleRequest;
import dev.ratel.api.dto.UpsertRuleRequest;
import dev.ratel.api.error.ApiError;
import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.LimiterBackend;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import dev.ratel.observability.RequestContextFilter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Admin CRUD for {@link LimitingRule} definitions.
 *
 * <pre>
 *   GET    /v1/admin/rules/{tenantId}              → list all rules for tenant
 *   GET    /v1/admin/rules/{tenantId}/{ruleId}     → get a single rule (404 if absent)
 *   POST   /v1/admin/rules/{tenantId}              → create a rule (409 if already exists)
 *   PUT    /v1/admin/rules/{tenantId}/{ruleId}     → upsert a rule (201 on create, 200 on update)
 *   DELETE /v1/admin/rules/{tenantId}/{ruleId}     → delete a rule (404 if absent)
 * </pre>
 *
 * <p>All endpoints require {@code ROLE_ADMIN}.
 */
@Validated
@RestController
@RequestMapping("/v1/admin/rules")
public class RuleAdminController {

    private static final Logger log = LoggerFactory.getLogger(RuleAdminController.class);

    /** Metric name for rule mutation operations (create / update / delete). */
    static final String ADMIN_MUTATIONS = "ratel.admin.rule.mutations";

    private final RuleRepository repository;
    private final LimiterBackend  backend;
    private final MeterRegistry   meterRegistry;
    private final int             maxRulesPerTenant;

    public RuleAdminController(RuleRepository repository, LimiterBackend backend,
                                MeterRegistry meterRegistry, RatelProperties props) {
        this.repository       = repository;
        this.backend          = backend;
        this.meterRegistry    = meterRegistry;
        this.maxRulesPerTenant = props.limiter().maxRulesPerTenant();
    }

    @GetMapping("/{tenantId}")
    public List<LimitingRule> listRules(
            @PathVariable @NotBlank @Size(max = 128) String tenantId) {
        return repository.findAllByTenant(tenantId);
    }

    @GetMapping("/{tenantId}/{ruleId}")
    public ResponseEntity<?> getRule(
            @PathVariable @Size(max = 128) String tenantId,
            @PathVariable @Size(max = 128) String ruleId) {

        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);
        return repository.findById(tenantId, ruleId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(ApiError.of(404, "Not Found",
                                "No rule found: " + ruleId, requestId)));
    }

    /**
     * Create-only. Returns 409 Conflict if a rule with the same ruleId already exists
     * for this tenant, preventing accidental overwrites. Use {@code PUT} to update.
     */
    @PostMapping("/{tenantId}")
    public ResponseEntity<?> createRule(
            @PathVariable @Size(max = 128) String tenantId,
            @Valid @RequestBody CreateRuleRequest req,
            Authentication authentication) {

        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);

        if (repository.findById(tenantId, req.ruleId()).isPresent()) {
            log.info("audit action=rule.create outcome=conflict tenant={} ruleId={} actor={} requestId={}",
                    tenantId, req.ruleId(), actorName(authentication), requestId);
            meterRegistry.counter(ADMIN_MUTATIONS, "action", "create", "outcome", "conflict").increment();
            return ResponseEntity.status(409)
                    .body(ApiError.of(409, "Conflict",
                            "Rule already exists: " + req.ruleId()
                                    + ". Use PUT to update.", requestId));
        }

        int currentCount = repository.findAllByTenant(tenantId).size();
        if (currentCount >= maxRulesPerTenant) {
            log.warn("audit action=rule.create outcome=limit_exceeded tenant={} count={} max={} actor={} requestId={}",
                    tenantId, currentCount, maxRulesPerTenant, actorName(authentication), requestId);
            meterRegistry.counter(ADMIN_MUTATIONS, "action", "create", "outcome", "limit_exceeded").increment();
            return ResponseEntity.status(422)
                    .body(ApiError.of(422, "Unprocessable Entity",
                            "Tenant '" + tenantId + "' has reached the maximum rule limit ("
                                    + maxRulesPerTenant + "). Delete unused rules before creating new ones.",
                            requestId));
        }

        var rule = new LimitingRule(
                req.ruleId(),
                tenantId,
                req.algorithm(),
                req.limitRequests(),
                req.windowSeconds(),
                req.effectiveFailurePolicy());

        LimitingRule saved = repository.save(rule);
        log.info("audit action=rule.create outcome=created tenant={} ruleId={} algorithm={} "
                        + "limit={} windowSeconds={} actor={} requestId={}",
                tenantId, req.ruleId(), req.algorithm(),
                req.limitRequests(), req.windowSeconds(),
                actorName(authentication), requestId);
        meterRegistry.counter(ADMIN_MUTATIONS, "action", "create", "outcome", "created").increment();
        return ResponseEntity.status(201).body(saved);
    }

    /**
     * Upsert — idempotent create-or-update. Both tenant and rule IDs come from
     * the path. Returns 201 on creation, 200 on update.
     */
    @PutMapping("/{tenantId}/{ruleId}")
    public ResponseEntity<?> upsertRule(
            @PathVariable @Size(max = 128) String tenantId,
            @PathVariable @Size(max = 128) String ruleId,
            @Valid @RequestBody UpsertRuleRequest req,
            Authentication authentication) {

        boolean exists = repository.findById(tenantId, ruleId).isPresent();
        String action  = exists ? "updated" : "created";
        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);

        if (!exists) {
            int currentCount = repository.findAllByTenant(tenantId).size();
            if (currentCount >= maxRulesPerTenant) {
                log.warn("audit action=rule.upsert outcome=limit_exceeded tenant={} count={} max={} actor={} requestId={}",
                        tenantId, currentCount, maxRulesPerTenant, actorName(authentication), requestId);
                meterRegistry.counter(ADMIN_MUTATIONS, "action", "upsert", "outcome", "limit_exceeded").increment();
                return ResponseEntity.status(422)
                        .body(ApiError.of(422, "Unprocessable Entity",
                                "Tenant '" + tenantId + "' has reached the maximum rule limit ("
                                        + maxRulesPerTenant + "). Delete unused rules before creating new ones.",
                                requestId));
            }
        }

        var rule = new LimitingRule(
                ruleId,
                tenantId,
                req.algorithm(),
                req.limitRequests(),
                req.windowSeconds(),
                req.effectiveFailurePolicy());

        // Save first so any concurrent cache-miss reads the new rule from the repository,
        // then evict so the next check re-loads it.  Reversing this order would open a
        // window where a concurrent check re-caches the old rule after eviction.
        LimitingRule saved = repository.save(rule);
        backend.evict(tenantId, ruleId);
        log.info("audit action=rule.upsert outcome={} tenant={} ruleId={} algorithm={} "
                        + "limit={} windowSeconds={} actor={} requestId={}",
                action, tenantId, ruleId, req.algorithm(),
                req.limitRequests(), req.windowSeconds(),
                actorName(authentication), requestId);
        meterRegistry.counter(ADMIN_MUTATIONS, "action", "upsert", "outcome", action).increment();
        return exists
                ? ResponseEntity.ok(saved)
                : ResponseEntity.status(201).body(saved);
    }

    @DeleteMapping("/{tenantId}/{ruleId}")
    public ResponseEntity<ApiError> deleteRule(
            @PathVariable @Size(max = 128) String tenantId,
            @PathVariable @Size(max = 128) String ruleId,
            Authentication authentication) {

        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);

        if (repository.findById(tenantId, ruleId).isEmpty()) {
            log.info("audit action=rule.delete outcome=not_found tenant={} ruleId={} requestId={}",
                    tenantId, ruleId, requestId);
            return ResponseEntity.status(404)
                    .body(ApiError.of(404, "Not Found",
                            "No rule found: " + ruleId, requestId));
        }

        // Delete from repository first, then evict cache.  Any concurrent check that
        // cache-misses after deletion finds no rule in the repository (correct 404 behaviour)
        // rather than briefly serving stale cached state.
        repository.delete(tenantId, ruleId);
        backend.evict(tenantId, ruleId);
        log.info("audit action=rule.delete outcome=deleted tenant={} ruleId={} actor={} requestId={}",
                tenantId, ruleId, actorName(authentication), requestId);
        meterRegistry.counter(ADMIN_MUTATIONS, "action", "delete", "outcome", "deleted").increment();
        return ResponseEntity.noContent().build();
    }

    /** Returns a safe actor identifier from the authentication context (never a raw secret). */
    private static String actorName(Authentication auth) {
        return auth != null ? auth.getName() : "unknown";
    }
}
