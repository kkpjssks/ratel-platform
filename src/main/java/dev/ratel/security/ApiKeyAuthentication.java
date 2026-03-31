package dev.ratel.security;

import dev.ratel.domain.TenantContext;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Collection;

/** Spring Security token carrying the authenticated {@link TenantContext}. */
public final class ApiKeyAuthentication extends AbstractAuthenticationToken {

    private final TenantContext tenantContext;

    public ApiKeyAuthentication(TenantContext tenantContext,
                                Collection<? extends GrantedAuthority> authorities) {
        super(authorities);
        this.tenantContext = tenantContext;
        setAuthenticated(true);
    }

    public static ApiKeyAuthentication of(TenantContext ctx) {
        var authorities = ctx.roles().stream()
                .<GrantedAuthority>map(SimpleGrantedAuthority::new)
                .toList();
        return new ApiKeyAuthentication(ctx, authorities);
    }

    @Override public Object getCredentials() { return null; }
    @Override public Object getPrincipal()   { return tenantContext.tenantId(); }

    public TenantContext getTenantContext() { return tenantContext; }
}
