package dev.ratel.config;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link SeedRulesRunner}.
 *
 * <p>{@code SeedRulesRunner} is {@code @Profile("!test")} so it is excluded from
 * the Spring test context. These tests instantiate it directly to cover all branches.
 */
@ExtendWith(MockitoExtension.class)
class SeedRulesRunnerTest {

    @Mock RuleRepository repository;

    private static RatelProperties propsWithSeeds(List<RatelProperties.SeedRule> seeds) {
        return new RatelProperties(
                new RatelProperties.ServerProperties(0),
                new RatelProperties.SecurityProperties("admin-key", null, "AUTH_REQUIRED"),
                new RatelProperties.RedisProperties("redis://localhost:6379", 500, 200),
                new RatelProperties.LimiterProperties("FAIL_OPEN", 1000),
                null,
                seeds);
    }

    // ── Null / empty seeds ────────────────────────────────────────────────────

    @Test
    void run_nullSeeds_skipsWithoutError() throws Exception {
        var runner = new SeedRulesRunner(repository, propsWithSeeds(null));
        runner.run(null); // ApplicationArguments not used by the runner
        verify(repository, never()).save(any());
    }

    @Test
    void run_emptySeeds_skipsWithoutError() throws Exception {
        var runner = new SeedRulesRunner(repository, propsWithSeeds(List.of()));
        runner.run(null);
        verify(repository, never()).save(any());
    }

    // ── Existing rule is skipped ──────────────────────────────────────────────

    @Test
    void run_existingRule_isSkipped() throws Exception {
        var seed = new RatelProperties.SeedRule(
                "rule1", "tenant1", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_OPEN);
        when(repository.findById("tenant1", "rule1"))
                .thenReturn(Optional.of(new LimitingRule(
                        "rule1", "tenant1", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_OPEN)));

        new SeedRulesRunner(repository, propsWithSeeds(List.of(seed))).run(null);

        verify(repository, never()).save(any());
    }

    // ── New rule is saved ─────────────────────────────────────────────────────

    @Test
    void run_newRule_isSaved() throws Exception {
        var seed = new RatelProperties.SeedRule(
                "rule1", "tenant1", AlgorithmType.FIXED_WINDOW, 100, 30, FailurePolicy.FAIL_CLOSED);
        when(repository.findById("tenant1", "rule1")).thenReturn(Optional.empty());

        new SeedRulesRunner(repository, propsWithSeeds(List.of(seed))).run(null);

        ArgumentCaptor<LimitingRule> captor = ArgumentCaptor.forClass(LimitingRule.class);
        verify(repository).save(captor.capture());
        LimitingRule saved = captor.getValue();
        assertEquals("rule1",             saved.ruleId());
        assertEquals("tenant1",           saved.tenantId());
        assertEquals(AlgorithmType.FIXED_WINDOW, saved.algorithm());
        assertEquals(100,                  saved.limitRequests());
        assertEquals(30,                   saved.windowSeconds());
        assertEquals(FailurePolicy.FAIL_CLOSED, saved.failurePolicy());
    }

    @Test
    void run_mixedSeeds_savesNewSkipsExisting() throws Exception {
        var existing = new RatelProperties.SeedRule(
                "existing", "t", AlgorithmType.TOKEN_BUCKET, 10, 60, null);
        var newSeed = new RatelProperties.SeedRule(
                "new", "t", AlgorithmType.TOKEN_BUCKET, 5, 60, null);

        when(repository.findById("t", "existing"))
                .thenReturn(Optional.of(new LimitingRule(
                        "existing", "t", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_OPEN)));
        when(repository.findById("t", "new")).thenReturn(Optional.empty());

        new SeedRulesRunner(repository, propsWithSeeds(List.of(existing, newSeed))).run(null);

        verify(repository, times(1)).save(any());
    }

    // ── SeedRule.effectiveFailurePolicy ──────────────────────────────────────

    @Test
    void seedRule_effectiveFailurePolicy_null_returnsFAIL_OPEN() {
        var seed = new RatelProperties.SeedRule(
                "r", "t", AlgorithmType.TOKEN_BUCKET, 10, 60, null);
        assertEquals(FailurePolicy.FAIL_OPEN, seed.effectiveFailurePolicy());
    }

    @Test
    void seedRule_effectiveFailurePolicy_nonNull_returnsConfiguredValue() {
        var seed = new RatelProperties.SeedRule(
                "r", "t", AlgorithmType.TOKEN_BUCKET, 10, 60, FailurePolicy.FAIL_CLOSED);
        assertEquals(FailurePolicy.FAIL_CLOSED, seed.effectiveFailurePolicy());
    }
}
