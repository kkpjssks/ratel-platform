package dev.ratel.domain;

/** Per-algorithm operational statistics snapshot. */
public record LimiterStats(
        String algorithm,
        long   activeKeys,
        long   totalRequests,
        long   allowedRequests,
        long   deniedRequests
) {}
