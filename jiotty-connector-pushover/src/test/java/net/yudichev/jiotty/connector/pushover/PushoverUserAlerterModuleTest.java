package net.yudichev.jiotty.connector.pushover;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import org.junit.jupiter.api.Test;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

class PushoverUserAlerterModuleTest {
    @Test
    void createInjector() {
        ExposedKeyModule<UserAlerter> module = PushoverUserAlerterModule.builder().setApiToken(literally("api-token")).build();

        var injector = Guice.createInjector(HttpClientFactoryModule.builder().build(), module);

        assertThat(injector.getInstance(module.getExposedKey())).isNotNull();
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }
}
