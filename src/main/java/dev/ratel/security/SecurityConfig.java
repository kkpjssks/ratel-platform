package dev.ratel.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ratel.api.error.ApiError;
import dev.ratel.config.properties.RatelProperties;
import dev.ratel.observability.RequestContextFilter;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.util.UUID;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final RatelProperties props;
    private final ObjectMapper objectMapper;

    public SecurityConfig(RatelProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        var prometheusMode = props.security() != null
                ? props.security().prometheusAccess()
                : "AUTH_REQUIRED";

        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .anonymous(AbstractHttpConfigurer::disable)
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, res, e) -> writeError(res, 401, "Unauthorized", "Authentication required"))
                .accessDeniedHandler((req, res, e)       -> writeError(res, 403, "Forbidden",      "Insufficient permissions")))
            .addFilterBefore(new ApiKeyAuthenticationFilter(props),
                             UsernamePasswordAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // health: public (liveness/readiness probes need no credentials)
                // info: admin-only — build/git metadata could aid attackers if exposed publicly
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers("/actuator/prometheus")
                    .access(new PrometheusAccessManager(prometheusMode))
                .requestMatchers("/actuator/**").hasRole("ADMIN")
                .requestMatchers(HttpMethod.POST, "/v1/check").hasRole("CHECK")
                .requestMatchers("/v1/admin/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            );

        return http.build();
    }

    /**
     * Writes a uniform JSON error body (same shape as {@link ApiError}) to the response.
     * Called by the authentication entry point (401) and access-denied handler (403) so that
     * auth failures return the same JSON contract as all other error responses.
     *
     * <p>{@link dev.ratel.observability.RequestContextFilter} runs at order -101 (before Spring
     * Security at -100), so MDC is always populated and the {@code X-Request-Id} response header
     * is always set before this handler is called. The explicit header write below is a
     * belt-and-suspenders guard: it ensures the body {@code requestId} and response header
     * always match even if filter ordering is ever changed.
     */
    private void writeError(jakarta.servlet.http.HttpServletResponse res,
                            int status, String error, String message)
            throws java.io.IOException {
        String requestId = MDC.get(RequestContextFilter.MDC_REQUEST_ID);
        if (requestId == null) requestId = UUID.randomUUID().toString();
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        // Ensure header matches body — idempotent when RequestContextFilter already set it.
        res.setHeader(RequestContextFilter.REQUEST_ID_HEADER, requestId);
        objectMapper.writeValue(res.getWriter(), ApiError.of(status, error, message, requestId));
    }
}
