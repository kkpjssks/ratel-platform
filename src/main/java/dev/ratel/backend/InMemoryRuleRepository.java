package dev.ratel.backend;

import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link RuleRepository} backed by a {@link ConcurrentHashMap}.
 *
 * <p>State is not persisted across restarts. Phase 4 will introduce a
 * Redis- or database-backed implementation for durability.
 */
@Component
public class InMemoryRuleRepository implements RuleRepository {

    private final ConcurrentHashMap<String, LimitingRule> rules = new ConcurrentHashMap<>();

    @Override
    public Optional<LimitingRule> findById(String tenantId, String ruleId) {
        return Optional.ofNullable(rules.get(key(tenantId, ruleId)));
    }

    @Override
    public List<LimitingRule> findAllByTenant(String tenantId) {
        return rules.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .toList();
    }

    @Override
    public LimitingRule save(LimitingRule rule) {
        rules.put(key(rule.tenantId(), rule.ruleId()), rule);
        return rule;
    }

    @Override
    public void delete(String tenantId, String ruleId) {
        rules.remove(key(tenantId, ruleId));
    }

    private static String key(String tenantId, String ruleId) {
        return tenantId + ":" + ruleId;
    }
}
