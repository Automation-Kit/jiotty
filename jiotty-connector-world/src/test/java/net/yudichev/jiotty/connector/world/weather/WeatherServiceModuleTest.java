package net.yudichev.jiotty.connector.world.weather;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.time.TimeModule;
import org.junit.jupiter.api.Test;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

class WeatherServiceModuleTest {
    @Test
    void createInjector() {
        ExposedKeyModule<WeatherService> module = WeatherServiceModule.builder().setApiKey(literally("api-key")).build();

        var injector = Guice.createInjector(TimeModule.builder().build(), ExecutorModule.builder().build(), HttpClientFactoryModule.builder().build(), module);

        assertThat(injector.getInstance(module.getExposedKey())).isNotNull();
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }
}
