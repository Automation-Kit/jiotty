package net.yudichev.jiotty.common.metrics;

import com.google.inject.Module;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.inject.Singleton;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponentModule;
import net.yudichev.jiotty.common.inject.BindingSpec;
import net.yudichev.jiotty.common.lang.TypedBuilder;
import net.yudichev.jiotty.common.rest.RestServerModule;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forAnnotation;

/// Wires a single-process Prometheus metrics stack. The module exposes [MeterRegistry] and its concrete [PrometheusMeterRegistry] for application code to
/// instrument against. An internal admin REST server serves the registry scrape on `/metrics`.
///
/// The scrape port defaults to `9101`, and [Builder#withListenPort] overrides it. Reaching that port is the caller's responsibility, typically through a
/// sibling Prometheus container on the docker network.
///
/// The registry carries the JVM metrics:
/// - garbage collection and memory;
/// - threads and class loading;
/// - processor and uptime.
///
/// Every meter carries the common tags from [Builder#withCommonTag]. A [Timer] publishes a percentile histogram only if the timer is
/// built with [Timer.Builder#publishPercentileHistogram()].
public final class MetricsModule extends BaseLifecycleComponentModule {
    /// The key of the common tag that names the application whose process publishes the meters.
    public static final String APPLICATION_TAG = "application";

    private final BindingSpec<Integer> listenPortSpec;
    private final Tags commonTags;

    private MetricsModule(BindingSpec<Integer> listenPortSpec, Tags commonTags) {
        this.listenPortSpec = checkNotNull(listenPortSpec);
        this.commonTags = checkNotNull(commonTags);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected void configure() {
        installLifecycleComponentModule(RestServerModule.builder()
                                                        .withAnnotation(forAnnotation(MetricsHttpHandler.Dependency.class))
                                                        .withListenPort(listenPortSpec)
                                                        .build());
        registerLifecycleComponent(JvmMetricsBinder.class);
        registerLifecycleComponent(MetricsHttpHandler.class);

        bind(Tags.class).annotatedWith(PrometheusMeterRegistryProvider.CommonTags.class).toInstance(commonTags);
        bind(PrometheusMeterRegistry.class).toProvider(PrometheusMeterRegistryProvider.class).in(Singleton.class);
        bind(MeterRegistry.class).to(PrometheusMeterRegistry.class);
        expose(MeterRegistry.class);
        expose(PrometheusMeterRegistry.class);
    }

    public static final class Builder implements TypedBuilder<Module> {
        private BindingSpec<Integer> listenPortSpec = literally(9101);
        private Tags commonTags = Tags.empty();

        public Builder withListenPort(BindingSpec<Integer> listenPortSpec) {
            this.listenPortSpec = checkNotNull(listenPortSpec);
            return this;
        }

        public Builder withCommonTag(String key, String value) {
            commonTags = commonTags.and(key, value);
            return this;
        }

        @Override
        public Module build() {
            return new MetricsModule(listenPortSpec, commonTags);
        }
    }
}
