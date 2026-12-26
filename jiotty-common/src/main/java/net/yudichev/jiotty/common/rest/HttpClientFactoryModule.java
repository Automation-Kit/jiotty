package net.yudichev.jiotty.common.rest;

import com.google.inject.multibindings.OptionalBinder;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Singleton;
import net.yudichev.jiotty.common.inject.BaseExposedKeyModule;
import net.yudichev.jiotty.common.inject.BaseModuleBuilder;
import net.yudichev.jiotty.common.inject.SpecifiedAnnotation;

import static net.yudichev.jiotty.common.inject.BaseModuleBuilder.simpleBuilder;

/// Exposes the [HttpClientFactory]. The clients that the factory builds record their calls in the injector's [MeterRegistry] when the injector binds one, and
/// record nothing otherwise.
public final class HttpClientFactoryModule extends BaseExposedKeyModule<HttpClientFactory> {
    private HttpClientFactoryModule(SpecifiedAnnotation specifiedAnnotation) {
        super(specifiedAnnotation);
    }

    public static BaseModuleBuilder<HttpClientFactory, ?> builder() {
        return simpleBuilder(HttpClientFactoryModule::new);
    }

    @Override
    protected void configure() {
        OptionalBinder.newOptionalBinder(binder(), MeterRegistry.class);
        bind(exposedKey).to(HttpClientFactoryImpl.class).in(Singleton.class);
        expose(exposedKey);
    }
}
