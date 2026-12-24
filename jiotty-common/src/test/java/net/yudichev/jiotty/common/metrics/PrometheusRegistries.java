package net.yudichev.jiotty.common.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

/// A utility for creating Prometheus registries.
public final class PrometheusRegistries {
    private PrometheusRegistries() {
    }

    /// @return the registry that [PrometheusMeterRegistryProvider] creates, without common tags
    public static MeterRegistry createPrometheusRegistry() {
        return new PrometheusMeterRegistryProvider(Tags.empty()).get();
    }
}
