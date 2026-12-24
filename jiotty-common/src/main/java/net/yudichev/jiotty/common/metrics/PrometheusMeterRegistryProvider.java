package net.yudichev.jiotty.common.metrics;

import com.google.inject.BindingAnnotation;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/// A provider of a [PrometheusMeterRegistry] in which every meter carries the common tags.
///
/// A [Timer] of the registry exports a count, a sum and a maximum. A timer built with [Timer.Builder#publishPercentileHistogram()] also exports about 70
/// `_bucket` series for each set of tag values.
public final class PrometheusMeterRegistryProvider implements Provider<PrometheusMeterRegistry> {
    private final Tags commonTags;

    @Inject
    public PrometheusMeterRegistryProvider(@CommonTags Tags commonTags) {
        this.commonTags = checkNotNull(commonTags);
    }

    @Override
    public PrometheusMeterRegistry get() {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        if (commonTags.iterator().hasNext()) {
            registry.config().meterFilter(MeterFilter.commonTags(commonTags));
        }
        return registry;
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface CommonTags {
    }
}
