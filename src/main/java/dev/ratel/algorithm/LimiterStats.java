package dev.ratel.algorithm;

/**
 * Point-in-time snapshot of a rate limiter's operational statistics.
 *
 * @param algorithm      name of the algorithm
 * @param activeKeys     number of keys currently tracked in memory
 * @param totalRequests  total calls to tryAcquire since creation
 * @param allowedRequests requests that were permitted
 * @param deniedRequests  requests that were rejected
 */
public record LimiterStats(
        String algorithm,
        long activeKeys,
        long totalRequests,
        long allowedRequests,
        long deniedRequests
) {}
