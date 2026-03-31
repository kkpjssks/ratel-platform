package dev.ratel.api.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Inbound payload for {@code POST /v1/check}.
 *
 * <p>{@code tokens} defaults to 1 if omitted — the common case of consuming
 * a single request unit. Higher values support weighted consumption
 * (e.g. bulk API calls that should count as N requests).
 */
public record CheckRequest(

        @NotBlank
        @Size(max = 128)
        String tenantId,

        /** The entity being rate-limited: user ID, IP, API client, etc. */
        @NotBlank
        @Size(max = 512)
        String key,

        /** References the pre-configured {@link dev.ratel.domain.LimitingRule}. */
        @NotBlank
        @Size(max = 128)
        String ruleId,

        /** Tokens to consume. Defaults to 1 if not provided. Max 1000 prevents O(n) abuse. */
        @Min(1) @Max(1_000)
        Integer tokens,

        /**
         * Optional: if {@code true} evaluate the rule but do not consume tokens.
         * Used for pre-flight checks. Defaults to {@code false}.
         */
        Boolean dryRun

) {
    /** Canonical tokens value — never null after construction. */
    public int effectiveTokens() {
        return tokens == null ? 1 : tokens;
    }

    public boolean isDryRun() {
        return Boolean.TRUE.equals(dryRun);
    }
}
