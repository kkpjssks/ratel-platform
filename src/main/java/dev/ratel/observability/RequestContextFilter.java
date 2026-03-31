package dev.ratel.observability;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that:
 * <ol>
 *   <li>Reads or generates a {@code X-Request-Id} correlation ID.</li>
 *   <li>Populates SLF4J MDC so every log line in the request thread includes
 *       {@code requestId}, making distributed tracing trivial.</li>
 *   <li>Echoes {@code X-Request-Id} back in the response so callers can
 *       correlate their logs with server logs.</li>
 *   <li>Clears the MDC after the request to prevent thread-pool leakage.</li>
 * </ol>
 *
 * <p><strong>Filter order:</strong> must run before Spring Security (default order -100)
 * so that MDC is populated and {@code X-Request-Id} is set on the response before any
 * authentication/authorization rejection can occur. This ensures auth failure error bodies
 * and the {@code X-Request-Id} response header always carry the same correlation ID.
 */
@Component("ratelMdcContextFilter")
@Order(-101)
public class RequestContextFilter extends OncePerRequestFilter {

    public static final String REQUEST_ID_HEADER  = "X-Request-Id";
    public static final String MDC_REQUEST_ID     = "requestId";

    /** Max length accepted from inbound header — prevents oversized values in logs/responses. */
    static final int MAX_REQUEST_ID_LENGTH = 128;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String requestId = request.getHeader(REQUEST_ID_HEADER);
        if (requestId == null || requestId.isBlank()) {
            requestId = UUID.randomUUID().toString();
        } else {
            // Strip CRLF to prevent HTTP response-splitting; truncate to bound log/header size.
            requestId = requestId.replaceAll("[\r\n]", "");
            if (requestId.length() > MAX_REQUEST_ID_LENGTH) {
                requestId = requestId.substring(0, MAX_REQUEST_ID_LENGTH);
            }
        }

        MDC.put(MDC_REQUEST_ID, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);

        try {
            chain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }
}
