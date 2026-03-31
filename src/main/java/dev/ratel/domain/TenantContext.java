package dev.ratel.domain;

import java.util.Set;

/**
 * Authenticated tenant, resolved from an API key.
 *
 * <p>{@code roles} contains Spring Security authority strings
 * (e.g. {@code "ROLE_CHECK"}, {@code "ROLE_ADMIN"}).
 */
public record TenantContext(
        String      tenantId,
        String      apiKeyId,
        Set<String> roles
) {}
