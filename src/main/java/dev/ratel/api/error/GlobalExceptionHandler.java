package dev.ratel.api.error;

import dev.ratel.observability.RequestContextFilter;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;
import java.util.UUID;

/**
 * Translates exceptions to {@link ApiError} responses.
 *
 * <p>Produces uniform JSON error bodies for all controller exceptions.
 * Stack traces are logged server-side; only safe summaries are sent to clients.
 *
 * <p>Request IDs are always read from MDC (populated and sanitized by
 * {@link RequestContextFilter}) — never from raw request headers — to
 * prevent log injection via a crafted {@code X-Request-Id} header value.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiError.of(400, "Bad Request", "Malformed or missing request body", requestId()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex) {
        List<String> details = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .toList();
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiError.withDetails(400, "Bad Request", "Validation failed", requestId(), details));
    }

    /** Handles constraint violations on path variables and method parameters (@Validated controllers). */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> handleConstraintViolation(ConstraintViolationException ex) {
        List<String> details = ex.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .toList();
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiError.withDetails(400, "Bad Request", "Validation failed", requestId(), details));
    }

    // NOTE: AuthenticationException and AccessDeniedException are intentionally NOT handled here.
    // Spring Security's ExceptionTranslationFilter intercepts both in the filter chain before
    // DispatcherServlet is reached. The actual 401/403 JSON responses are produced by
    // SecurityConfig.writeError(), which reads requestId from MDC for consistent traceability.
    // Adding @ExceptionHandler for these types here would be dead code.

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception ex) {
        String requestId = requestId();
        log.error("Unhandled exception [requestId={}]", requestId, ex);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiError.of(500, "Internal Server Error", "An unexpected error occurred", requestId));
    }

    /**
     * Returns the sanitized request ID already placed in MDC by {@link RequestContextFilter}.
     * Falls back to a fresh UUID when called outside the normal filter scope (e.g. container
     * startup errors). The MDC value has already had CRLF stripped and been length-capped,
     * so it is safe to include in logs and error response bodies.
     */
    private static String requestId() {
        String id = MDC.get(RequestContextFilter.MDC_REQUEST_ID);
        return id != null ? id : UUID.randomUUID().toString();
    }
}
