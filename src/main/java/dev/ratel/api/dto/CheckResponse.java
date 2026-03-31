package dev.ratel.api.dto;

import dev.ratel.domain.RateDecision;

/**
 * Outbound payload for {@code POST /v1/check}.
 *
 * <p>{@code backend} is {@code "redis"}, {@code "memory"}, {@code "fail-open"},
 * or {@code "fail-closed"} — callers can use this to detect degraded operation.
 *
 * <h3>Degraded-mode field semantics</h3>
 * When {@code backend} is {@code "fail-open"} or {@code "fail-closed"}:
 * <ul>
 *   <li>{@code remaining} is {@code -1} — capacity is unknown; do not display to end-users.</li>
 *   <li>{@code retryAfterMs} is {@code -1} for fail-closed — no meaningful retry hint.</li>
 *   <li>{@code algorithm} is {@code "none"} — no algorithm ran.</li>
 * </ul>
 */
public record CheckResponse(
        boolean allowed,
        String  algorithm,
        long    remaining,
        long    retryAfterMs,
        String  ruleId,
        String  backend,
        String  requestId
) {
    /** Sentinel value indicating that remaining capacity is unknown (degraded mode). */
    public static final long REMAINING_UNKNOWN = -1L;

    public static CheckResponse from(RateDecision decision) {
        // Map the internal Long.MAX_VALUE sentinel to -1 so API clients never receive
        // a nonsense value. Clients should check `backend` to detect degraded mode.
        long remaining = decision.remaining() == Long.MAX_VALUE
                ? REMAINING_UNKNOWN
                : decision.remaining();
        return new CheckResponse(
                decision.allowed(),
                decision.algorithm(),
                remaining,
                decision.retryAfterMs(),
                decision.ruleId(),
                decision.backend(),
                decision.requestId()
        );
    }
}
