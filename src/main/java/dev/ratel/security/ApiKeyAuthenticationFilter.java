package dev.ratel.security;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves an API key from the {@code X-Api-Key} header and populates
 * the Spring Security context with an {@link ApiKeyAuthentication}.
 *
 * <h3>Security design</h3>
 * <ul>
 *   <li>All configured keys are SHA-256 hashed at startup — plaintext secrets
 *       are not retained in memory after construction.</li>
 *   <li>Admin key comparison uses {@link MessageDigest#isEqual} on fixed-length
 *       32-byte hashes — constant-time, immune to length-based timing attacks.</li>
 *   <li>Check key lookup is performed on the hash, not the plaintext — HashMap
 *       equality on hashes does not leak secret bits even under timing analysis.</li>
 *   <li>Keys longer than {@value #MAX_KEY_LENGTH} bytes are rejected before any
 *       hashing occurs, preventing hash-computation DoS.</li>
 *   <li>The raw API key is never stored in {@link TenantContext} — only a masked
 *       suffix is kept for audit/logging purposes.</li>
 * </ul>
 *
 * <h3>Key rotation</h3>
 * To rotate a key, update the {@code ratel.security.admin-key} or
 * {@code ratel.security.check-keys} configuration and restart the service.
 * A rolling restart with a brief overlap period allows zero-downtime rotation:
 * deploy the new secret, update clients, then remove the old secret.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);

    static final String API_KEY_HEADER        = "X-Api-Key";
    static final int    MAX_KEY_LENGTH        = 512;
    /** Maximum Content-Length we accept — reject larger payloads before any parsing. */
    static final int    MAX_REQUEST_BODY_BYTES = 16_384; // 16 KB

    /** Well-known default key printed in application.yml — triggers a startup warning. */
    private static final String DEFAULT_ADMIN_KEY = "change-me-in-prod";

    private final byte[]                  adminKeyHash;
    private final Map<String, TenantContext> checkContextByKeyHash;

    public ApiKeyAuthenticationFilter(RatelProperties props) {
        var security = props.security();
        if (security == null || security.adminKey() == null || security.adminKey().isBlank()) {
            throw new IllegalStateException(
                    "ratel.security.admin-key must be a non-blank value");
        }

        if (DEFAULT_ADMIN_KEY.equals(security.adminKey())) {
            log.warn("SECURITY WARNING: ratel.security.admin-key is set to the well-known " +
                     "default value '{}'. This MUST be changed before any non-development " +
                     "deployment.", DEFAULT_ADMIN_KEY);
        }

        // Hash admin key immediately — plaintext is not kept.
        this.adminKeyHash = sha256(security.adminKey());

        // Pre-hash all check keys and build an immutable lookup map.
        var checkKeys = security.checkKeys();
        if (checkKeys != null && !checkKeys.isEmpty()) {
            var map = new HashMap<String, TenantContext>(checkKeys.size() * 2);
            checkKeys.forEach((rawKey, tenantId) ->
                    map.put(hashToBase64(rawKey),
                            new TenantContext(tenantId, maskKey(rawKey), Set.of("ROLE_CHECK"))));
            this.checkContextByKeyHash = Collections.unmodifiableMap(map);
        } else {
            this.checkContextByKeyHash = Collections.emptyMap();
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {

        // Reject oversized payloads before any deserialization or business logic.
        // Only applies when Content-Length is declared; chunked bodies are bounded
        // by Jackson's StreamReadConstraints configured in BackendConfig.
        int contentLength = request.getContentLength();
        if (contentLength > MAX_REQUEST_BODY_BYTES) {
            response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                    "Request body exceeds the maximum allowed size");
            return;
        }

        String key = request.getHeader(API_KEY_HEADER);
        if (key != null
                && key.length() <= MAX_KEY_LENGTH
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            resolve(key).ifPresent(ctx ->
                    SecurityContextHolder.getContext()
                            .setAuthentication(ApiKeyAuthentication.of(ctx)));
        }
        chain.doFilter(request, response);
    }

    Optional<TenantContext> resolve(String rawKey) {
        byte[] incoming = sha256(rawKey);

        // Constant-time admin key comparison — both operands are 32-byte SHA-256 digests.
        if (MessageDigest.isEqual(incoming, adminKeyHash)) {
            return Optional.of(new TenantContext("__admin__", "admin",
                    Set.of("ROLE_ADMIN", "ROLE_CHECK")));
        }

        // Check key lookup — comparison is on hashes, not secrets.
        TenantContext ctx = checkContextByKeyHash.get(Base64.getEncoder().encodeToString(incoming));
        return Optional.ofNullable(ctx);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String hashToBase64(String value) {
        return Base64.getEncoder().encodeToString(sha256(value));
    }

    /**
     * Returns a masked key identifier safe for logs: {@code "****<last4>"}.
     * Only used to populate {@link TenantContext#apiKeyId()} — never the raw secret.
     */
    static String maskKey(String rawKey) {
        if (rawKey.length() <= 4) return "****";
        return "****" + rawKey.substring(rawKey.length() - 4);
    }
}
