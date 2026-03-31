package dev.ratel.config;

import com.fasterxml.jackson.core.StreamReadConstraints;
import dev.ratel.util.Clock;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires infrastructure beans needed by the rate-limiting backend.
 */
@Configuration
public class BackendConfig {

    /**
     * Production clock backed by {@link System#nanoTime()}.
     * Tests override this bean with {@link dev.ratel.util.FakeClock} for deterministic time.
     */
    @Bean
    Clock clock() {
        return System::nanoTime;
    }

    /**
     * Caps Jackson's parser limits to prevent oversized or deeply-nested JSON request bodies
     * from consuming excessive memory before field-level validation kicks in.
     *
     * <ul>
     *   <li>{@code maxStringLength}  — longest string value in any field (4 096 chars).</li>
     *   <li>{@code maxNestingDepth}  — maximum object/array nesting depth (10 levels).</li>
     *   <li>{@code maxNumberLength}  — longest numeric literal (20 digits — safely covers
     *       {@code Long.MAX_VALUE}; prevents BigDecimal allocation attacks with 10 000-digit
     *       numbers).</li>
     * </ul>
     *
     * All inbound {@code @RequestBody} payloads share this factory, so limits apply
     * uniformly across {@code /v1/check} and {@code /v1/admin/rules/**}.
     */
    @Bean
    Jackson2ObjectMapperBuilderCustomizer jacksonReadConstraints() {
        return builder -> builder.postConfigurer(mapper ->
                mapper.getFactory().setStreamReadConstraints(
                        StreamReadConstraints.builder()
                                .maxStringLength(4_096)
                                .maxNestingDepth(10)
                                .maxNumberLength(20)
                                .build()));
    }
}
