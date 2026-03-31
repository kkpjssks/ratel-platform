package dev.ratel.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Micrometer/Prometheus observability configuration.
 *
 * <p>Registers standard JVM + system binders so the Prometheus scrape endpoint
 * exposes heap, GC, thread, and CPU metrics out of the box.
 */
@Configuration
public class ObservabilityConfig {

    @Bean
    public JvmMemoryMetrics jvmMemoryMetrics(MeterRegistry registry) {
        var binder = new JvmMemoryMetrics();
        binder.bindTo(registry);
        return binder;
    }

    @Bean
    public JvmGcMetrics jvmGcMetrics(MeterRegistry registry) {
        var binder = new JvmGcMetrics();
        binder.bindTo(registry);
        return binder;
    }

    @Bean
    public JvmThreadMetrics jvmThreadMetrics(MeterRegistry registry) {
        var binder = new JvmThreadMetrics();
        binder.bindTo(registry);
        return binder;
    }

    @Bean
    public ProcessorMetrics processorMetrics(MeterRegistry registry) {
        var binder = new ProcessorMetrics();
        binder.bindTo(registry);
        return binder;
    }
}
