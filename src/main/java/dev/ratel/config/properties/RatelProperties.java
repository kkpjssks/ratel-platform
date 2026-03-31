package dev.ratel.config.properties;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.List;
import java.util.Map;

/**
 * Strongly-typed configuration bound from the {@code ratel.*} namespace.
 *
 * <p>Validated at startup — missing/invalid values prevent the application from starting.
 */
@Validated
@ConfigurationProperties(prefix = "ratel")
public record RatelProperties(

        @Valid
        ServerProperties server,

        @Valid
        SecurityProperties security,

        @Valid
        RedisProperties redis,

        @Valid
        LimiterProperties limiter,

        @Valid
        MetricsProperties metrics,

        /**
         * Optional list of rules to seed into the repository at startup.
         * Existing rules (already stored in Redis) are never overwritten.
         */
        List<SeedRule> seedRules

) {

    // ── Nested records ────────────────────────────────────────────────

    public record ServerProperties(
            @Min(0) int port   // 0 = OS-assigned random port (valid in tests)
    ) {}

    public record SecurityProperties(
            /** Master admin key — grants ROLE_ADMIN + ROLE_CHECK. Must not be blank. */
            @NotBlank String adminKey,

            /**
             * Map of {@code apiKey → tenantId} for check-only access.
             * Grants ROLE_CHECK.
             */
            Map<String, String> checkKeys,

            /**
             * Prometheus scrape access mode: AUTH_REQUIRED | INTERNAL_ONLY | DISABLED.
             */
            String prometheusAccess
    ) {}

    public record RedisProperties(
            @NotBlank String uri,
            @Min(1) int connectTimeoutMs,
            @Min(1) int commandTimeoutMs
    ) {}

    public record MetricsProperties(
            /**
             * When {@code true}, {@code tenant} and {@code rule} tags are added to metrics.
             * Keep {@code false} (default) in production to prevent cardinality explosion.
             */
            boolean highCardinalityTags
    ) {}

    /**
     * Limiter-level configuration.
     *
     * <p>{@code failure-policy} is the global default applied when a
     * {@link SeedRule} does not specify its own {@code failurePolicy}.
     * Rules created via the admin API carry their own policy; this default
     * does not apply to them.
     */
    public record LimiterProperties(
            /**
             * Global default failure policy: {@code FAIL_OPEN} or {@code FAIL_CLOSED}.
             * Applied to seed rules that omit {@code failure-policy}.
             */
            @NotBlank String failurePolicy,

            /**
             * Maximum number of rules a single tenant may have.
             * Enforced on {@code POST} (create) and {@code PUT} (upsert of new rules).
             * Updates to existing rules are always allowed regardless of this value.
             * Range: 1–100,000. Default: 1000.
             */
            @Positive @Max(100_000) int maxRulesPerTenant
    ) {}

    /**
     * A single rule definition used to pre-populate the repository at startup.
     * {@code failurePolicy} defaults to {@code FAIL_OPEN} if omitted in config.
     */
    public record SeedRule(
            @NotBlank String      ruleId,
            @NotBlank String      tenantId,
            AlgorithmType         algorithm,
            @Positive @Max(1_000_000) long limitRequests,
            @Positive @Max(86_400)    long windowSeconds,
            FailurePolicy         failurePolicy
    ) {
        public FailurePolicy effectiveFailurePolicy() {
            return failurePolicy != null ? failurePolicy : FailurePolicy.FAIL_OPEN;
        }
    }
}
