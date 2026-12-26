package net.yudichev.jiotty.connector.tesla.wallconnector;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import org.junit.jupiter.api.Test;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

class TeslaWallConnectorModuleTest {
    @Test
    void createInjector() {
        ExposedKeyModule<TeslaWallConnector> module = TeslaWallConnectorModule.builder().setHostAddress(literally("192.0.2.1")).build();

        var injector = Guice.createInjector(HttpClientFactoryModule.builder().build(), module);

        assertThat(injector.getInstance(module.getExposedKey())).isNotNull();
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }
}
