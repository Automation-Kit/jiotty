package net.yudichev.jiotty.connector.slide;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.time.TimeModule;
import org.junit.jupiter.api.Test;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SlideServiceModuleTest {
    @Test
    void localConnection_exposesTheLocalService() {
        assertExposesTheServiceAsALifecycleComponent(SlideServiceModule.builder()
                                                                       .setLocalConnection(literally("host"), literally("code"))
                                                                       .build(),
                                                     LocalSlideService.class);
    }

    @Test
    void positionVerification_exposesTheVerifyingService() {
        assertExposesTheServiceAsALifecycleComponent(SlideServiceModule.builder()
                                                                       .setLocalConnection(literally("host"), literally("code"))
                                                                       .withPositionVerification()
                                                                       .build(),
                                                     VerifyingSlideService.class);
    }

    @Test
    void build_withoutALocalConnection_fails() {
        SlideServiceModule.Builder builder = SlideServiceModule.builder();

        assertThatThrownBy(builder::build).isInstanceOf(NullPointerException.class).hasMessage("setLocalConnection is required");
    }

    private static void assertExposesTheServiceAsALifecycleComponent(ExposedKeyModule<SlideService> module, Class<? extends SlideService> serviceType) {
        Injector injector = Guice.createInjector(TimeModule.builder().build(),
                                                 ExecutorModule.builder().build(),
                                                 HttpClientFactoryModule.builder().build(),
                                                 module);

        assertThat(module.getExposedKey()).isEqualTo(Key.get(SlideService.class));
        SlideService service = injector.getInstance(module.getExposedKey());
        assertThat(service).isInstanceOf(serviceType);
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).extracting(binding -> (Object) binding.getProvider().get())
                                                                                         .contains(service);
    }
}
