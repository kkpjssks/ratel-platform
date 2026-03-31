package dev.ratel.config;

import dev.ratel.config.properties.RatelProperties;
import dev.ratel.domain.LimitingRule;
import dev.ratel.domain.RuleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Seeds initial {@link LimitingRule} definitions from {@code ratel.seed-rules} config
 * into the {@link RuleRepository} at application startup.
 *
 * <p>Seeding is idempotent: a rule that already exists in the repository
 * (e.g. previously written to Redis) is never overwritten, so restarts are safe.
 *
 * <p>Example YAML:
 * <pre>
 * ratel:
 *   seed-rules:
 *     - rule-id: api-default
 *       tenant-id: acme
 *       algorithm: TOKEN_BUCKET
 *       limit-requests: 100
 *       window-seconds: 60
 *       failure-policy: FAIL_OPEN
 * </pre>
 */
@Component
@Profile("!test")
public class SeedRulesRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedRulesRunner.class);

    private final RuleRepository   repository;
    private final RatelProperties  props;

    public SeedRulesRunner(RuleRepository repository, RatelProperties props) {
        this.repository = repository;
        this.props      = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<RatelProperties.SeedRule> seeds = props.seedRules();
        if (seeds == null || seeds.isEmpty()) {
            log.debug("No seed rules configured — skipping rule seeding");
            return;
        }

        int seeded  = 0;
        int skipped = 0;
        for (RatelProperties.SeedRule seed : seeds) {
            if (repository.findById(seed.tenantId(), seed.ruleId()).isPresent()) {
                log.debug("Seed rule already exists, skipping: {}/{}", seed.tenantId(), seed.ruleId());
                skipped++;
                continue;
            }
            repository.save(new LimitingRule(
                    seed.ruleId(),
                    seed.tenantId(),
                    seed.algorithm(),
                    seed.limitRequests(),
                    seed.windowSeconds(),
                    seed.effectiveFailurePolicy()));
            log.info("Seeded rule: {}/{} algorithm={} limit={} window={}s",
                    seed.tenantId(), seed.ruleId(),
                    seed.algorithm(), seed.limitRequests(), seed.windowSeconds());
            seeded++;
        }

        log.info("Rule seeding complete: {} seeded, {} already existed", seeded, skipped);
    }
}
