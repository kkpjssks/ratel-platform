package dev.ratel.security;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.function.Supplier;

/**
 * Controls access to the Prometheus scrape endpoint based on the configured mode.
 *
 * <ul>
 *   <li>{@code AUTH_REQUIRED} — caller must have {@code ROLE_ADMIN}</li>
 *   <li>{@code INTERNAL_ONLY} — always permitted (firewall/network restriction expected)</li>
 *   <li>{@code DISABLED}      — always denied</li>
 * </ul>
 */
public final class PrometheusAccessManager
        implements AuthorizationManager<RequestAuthorizationContext> {

    private final String mode;

    public PrometheusAccessManager(String mode) {
        this.mode = mode == null ? "AUTH_REQUIRED" : mode.toUpperCase();
    }

    @Override
    public AuthorizationDecision check(Supplier<Authentication> authentication,
                                       RequestAuthorizationContext context) {
        return switch (mode) {
            case "DISABLED"       -> new AuthorizationDecision(false);
            case "INTERNAL_ONLY"  -> new AuthorizationDecision(true);
            default -> {
                Authentication auth = authentication.get();
                boolean granted = auth != null
                        && auth.isAuthenticated()
                        && auth.getAuthorities().stream()
                               .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
                yield new AuthorizationDecision(granted);
            }
        };
    }
}
