package dev.ratel.backend;

import dev.ratel.domain.AlgorithmType;
import dev.ratel.domain.FailurePolicy;
import dev.ratel.domain.LimitingRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryRuleRepositoryTest {

    InMemoryRuleRepository repo = new InMemoryRuleRepository();

    LimitingRule ruleA = new LimitingRule("rule-a", "tenant-1",
            AlgorithmType.TOKEN_BUCKET, 100, 60, FailurePolicy.FAIL_OPEN);
    LimitingRule ruleB = new LimitingRule("rule-b", "tenant-1",
            AlgorithmType.FIXED_WINDOW, 50, 30, FailurePolicy.FAIL_CLOSED);
    LimitingRule ruleC = new LimitingRule("rule-c", "tenant-2",
            AlgorithmType.SLIDING_WINDOW, 200, 120, FailurePolicy.FAIL_OPEN);

    @BeforeEach
    void seed() {
        repo.save(ruleA);
        repo.save(ruleB);
        repo.save(ruleC);
    }

    @Test
    void findById_returnsExistingRule() {
        var found = repo.findById("tenant-1", "rule-a");
        assertTrue(found.isPresent());
        assertEquals(ruleA, found.get());
    }

    @Test
    void findById_emptyForMissingRule() {
        assertTrue(repo.findById("tenant-1", "no-such-rule").isEmpty());
        assertTrue(repo.findById("no-such-tenant", "rule-a").isEmpty());
    }

    @Test
    void findAllByTenant_returnsTenantRulesOnly() {
        List<LimitingRule> t1Rules = repo.findAllByTenant("tenant-1");
        assertEquals(2, t1Rules.size());
        assertTrue(t1Rules.stream().allMatch(r -> r.tenantId().equals("tenant-1")));
    }

    @Test
    void findAllByTenant_emptyForUnknownTenant() {
        assertTrue(repo.findAllByTenant("nobody").isEmpty());
    }

    @Test
    void save_overwritesExistingRule() {
        var updated = new LimitingRule("rule-a", "tenant-1",
                AlgorithmType.LEAKY_BUCKET, 999, 60, FailurePolicy.FAIL_CLOSED);
        repo.save(updated);

        var found = repo.findById("tenant-1", "rule-a").orElseThrow();
        assertEquals(AlgorithmType.LEAKY_BUCKET, found.algorithm());
        assertEquals(999, found.limitRequests());
    }

    @Test
    void delete_removesRule() {
        repo.delete("tenant-1", "rule-a");
        assertTrue(repo.findById("tenant-1", "rule-a").isEmpty());
        // Other rules unaffected
        assertTrue(repo.findById("tenant-1", "rule-b").isPresent());
    }

    @Test
    void delete_noopForMissingRule() {
        assertDoesNotThrow(() -> repo.delete("tenant-1", "ghost"));
    }
}
