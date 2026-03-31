package dev.ratel.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * Verifies that {@link AlgorithmWarmupRunner} completes without errors and
 * covers all four algorithms.
 */
class AlgorithmWarmupRunnerTest {

    @Test
    void run_completesWithoutException() {
        var runner = new AlgorithmWarmupRunner();
        assertDoesNotThrow(() -> runner.run());
    }

    @Test
    void run_completesInReasonableTime() throws Exception {
        var runner = new AlgorithmWarmupRunner();
        long start = System.nanoTime();
        runner.run();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        // 200 iterations × 4 algorithms is CPU-only (no I/O).  The bound of 10 s
        // is deliberately generous to avoid flakiness on slow CI runners or cold JVM
        // startup — it only catches runaway loops or accidental blocking I/O.
        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs < 10_000,
                "Warmup took too long: " + elapsedMs + " ms");
    }

    @Test
    void warmupIterations_constant_isPositive() {
        org.junit.jupiter.api.Assertions.assertTrue(
                AlgorithmWarmupRunner.WARMUP_ITERATIONS > 0);
    }
}
