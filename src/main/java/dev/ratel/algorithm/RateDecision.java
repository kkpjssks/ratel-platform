package dev.ratel.algorithm;

/**
 * Immutable result of a single rate-limit check.
 *
 * @param allowed         true if the request is permitted
 * @param remainingTokens tokens/requests left in the current window or bucket
 * @param retryAfterNanos nanoseconds the caller should wait before retrying (0 if allowed)
 * @param algorithm       name of the algorithm that produced this decision
 */
public record RateDecision(
        boolean allowed,
        long remainingTokens,
        long retryAfterNanos,
        String algorithm
) {
    /** Convenience factory for an allowed decision. */
    public static RateDecision allow(long remaining, String algorithm) {
        return new RateDecision(true, remaining, 0L, algorithm);
    }

    /** Convenience factory for a denied decision. */
    public static RateDecision deny(long retryAfterNanos, String algorithm) {
        return new RateDecision(false, 0L, retryAfterNanos, algorithm);
    }
}
