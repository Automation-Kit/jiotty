package net.yudichev.jiotty.connector.world.sun;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SunriseSunsetTimesModuleTest {
    @Test
    void createInjector() {
        ExposedKeyModule<SunriseSunsetTimes> module = SunriseSunsetTimesModule.builder().build();

        var injector = Guice.createInjector(HttpClientFactoryModule.builder().build(), module);

        assertThat(injector.getInstance(module.getExposedKey())).isNotNull();
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }
}
