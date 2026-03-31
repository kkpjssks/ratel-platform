package dev.ratel.api.error;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/**
 * Standardised error response body.
 *
 * <p>All error responses use this shape so clients can parse errors uniformly.
 * {@code details} is omitted from the response when null/empty to keep
 * error payloads concise.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(
        int           status,
        String        error,
        String        message,
        String        requestId,
        Instant       timestamp,
        List<String>  details
) {
    public static ApiError of(int status, String error, String message, String requestId) {
        return new ApiError(status, error, message, requestId, Instant.now(), null);
    }

    public static ApiError withDetails(int status, String error, String message,
                                       String requestId, List<String> details) {
        return new ApiError(status, error, message, requestId, Instant.now(), details);
    }
}
