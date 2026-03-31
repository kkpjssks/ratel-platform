package dev.ratel.config;

import dev.ratel.algorithm.FixedWindowRateLimiter;
import dev.ratel.algorithm.LeakyBucketRateLimiter;
import dev.ratel.algorithm.RateLimiter;
import dev.ratel.algorithm.SlidingWindowRateLimiter;
import dev.ratel.algorithm.TokenBucketRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Warms up the JIT compiler on all four rate-limiting algorithm classes before the
 * application's readiness probe turns green.
 *
 * <p>Runs in the {@link CommandLineRunner} phase — after the Spring context is fully
 * refreshed but before {@link org.springframework.boot.context.event.ApplicationReadyEvent}
 * fires. This means Kubernetes will not route traffic until warmup is complete.
 *
 * <h3>What is warmed up</h3>
 * Each algorithm is exercised through {@value #WARMUP_ITERATIONS} iterations: the first
 * half drives the "allowed" path (bucket/window has capacity), the second half drives
 * the "denied" path (capacity exhausted). Both branches of the hot path are compiled.
 *
 * <h3>Why this matters</h3>
 * Without warmup, the first few hundred requests arriving after a cold start hit
 * interpreter-mode bytecode and trigger JIT compilation mid-flight, adding tens of
 * milliseconds of latency to those requests. Warmup moves that cost to startup.
 *
 * <p>Order is {@code 1} so it runs before {@link SeedRulesRunner} (which blocks on Redis).
 */
@Component
@Order(1)
public class AlgorithmWarmupRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(AlgorithmWarmupRunner.class);

    /** Iterations per algorithm — enough to trigger C1 JIT compilation (typically ~100). */
    static final int WARMUP_ITERATIONS = 200;

    /** Synthetic key used during warmup — never appears in real rate-limit state. */
    private static final String WARMUP_KEY = "__warmup__";

    @Override
    public void run(String... args) {
        long start = System.nanoTime();

        // Advance time by 1 ms per iteration so every tick is treated as a fresh request.
        // The first 100 calls are within capacity (allowed); the next 100 exceed it (denied).
        // Both code branches get compiled.
        long baseNanos = start;
        warmup(TokenBucketRateLimiter.forRule(100, 60),      baseNanos);
        warmup(new FixedWindowRateLimiter(100, 60),          baseNanos);
        warmup(new SlidingWindowRateLimiter(100, 60),        baseNanos);
        warmup(LeakyBucketRateLimiter.forRule(100, 60),      baseNanos);

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        log.info("Algorithm JIT warmup complete: {} iterations × 4 algorithms in {} ms",
                WARMUP_ITERATIONS, elapsedMs);
    }

    private static void warmup(RateLimiter limiter, long baseNanos) {
        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            // Advance time by 1 ms per call so the limiter sees continuous forward progress.
            limiter.tryAcquire(WARMUP_KEY, baseNanos + (long) i * 1_000_000L);
        }
    }
}
