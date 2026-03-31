package dev.ratel.api.dto;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Inbound payload for {@code PUT /v1/admin/rules/{tenantId}/{ruleId}}.
 *
 * <p>Both {@code tenantId} and {@code ruleId} come from the path, so the body
 * carries only the rule configuration fields.
 */
public record UpsertRuleRequest(

        @NotNull
        AlgorithmType algorithm,

        @Positive @Max(1_000_000)
        long limitRequests,

        /** Maximum 86400 s (24 h) — prevents unbounded window TTLs in Redis. */
        @Positive @Max(86_400)
        long windowSeconds,

        /** Defaults to {@code FAIL_OPEN} if omitted. */
        FailurePolicy failurePolicy

) {
    public FailurePolicy effectiveFailurePolicy() {
        return failurePolicy != null ? failurePolicy : FailurePolicy.FAIL_OPEN;
    }
}
