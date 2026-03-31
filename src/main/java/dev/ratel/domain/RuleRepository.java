package dev.ratel.domain;

import java.util.List;
import java.util.Optional;

/**
 * Port for loading and storing {@link LimitingRule} definitions.
 *
 * <p>Implementations may back this with in-memory state, Redis hashes,
 * a relational database, or a config file — callers are decoupled from the store.
 */
public interface RuleRepository {

    /**
     * Returns the rule identified by {@code (tenantId, ruleId)}, or empty if it does not exist.
     */
    Optional<LimitingRule> findById(String tenantId, String ruleId);

    /**
     * Returns all rules stored for {@code tenantId}.
     * Returns an empty list (never {@code null}) if the tenant has no rules.
     */
    List<LimitingRule> findAllByTenant(String tenantId);

    /**
     * Persists {@code rule}, overwriting any existing rule with the same
     * {@code (tenantId, ruleId)} combination (upsert semantics).
     *
     * @return the saved rule (same instance or a copy — depends on implementation)
     */
    LimitingRule save(LimitingRule rule);

    /**
     * Removes the rule identified by {@code (tenantId, ruleId)}.
     * A no-op if the rule does not exist — callers should check existence with
     * {@link #findById} first if a 404 response is required.
     */
    void delete(String tenantId, String ruleId);
}
