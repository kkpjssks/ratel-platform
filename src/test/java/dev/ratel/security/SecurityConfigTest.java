package dev.ratel.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.ratel.config.properties.RatelProperties;
import dev.ratel.observability.RequestContextFilter;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.MockedConstruction;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SecurityConfigTest {

    // ── filterChain: null security → prometheusMode defaults to AUTH_REQUIRED ──

    @Test
    void filterChain_nullSecurity_completeWithoutThrowing() throws Exception {
        var props = new RatelProperties(null, null, null, null, null, null);
        var config = new SecurityConfig(props, new ObjectMapper());

        var http = mock(org.springframework.security.config.annotation.web.builders.HttpSecurity.class,
                Answers.RETURNS_SELF);
        when(http.build()).thenReturn(mock(DefaultSecurityFilterChain.class));

        try (MockedConstruction<ApiKeyAuthenticationFilter> ignored =
                     mockConstruction(ApiKeyAuthenticationFilter.class)) {
            SecurityFilterChain result = config.filterChain(http);
            assertNotNull(result);
        }
    }

    // ── writeError: MDC absent → requestId generated as UUID ─────────────────

    @Test
    void writeError_nullMdcRequestId_generatesUuid() throws Exception {
        MDC.remove(RequestContextFilter.MDC_REQUEST_ID); // ensure absent

        var props = new RatelProperties(null, null, null, null, null, null);
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        var config = new SecurityConfig(props, mapper);

        Method m = SecurityConfig.class.getDeclaredMethod("writeError",
                jakarta.servlet.http.HttpServletResponse.class,
                int.class, String.class, String.class);
        m.setAccessible(true);

        var response = new MockHttpServletResponse();
        m.invoke(config, response, 401, "Unauthorized", "Auth required");

        var body = new ObjectMapper().readTree(response.getContentAsString());
        String requestId = body.get("requestId").asText();
        // UUID format: 8-4-4-4-12 hex chars
        assertTrue(requestId.matches(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                "generated requestId must be a UUID, got: " + requestId);
    }
}
