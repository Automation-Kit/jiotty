package net.yudichev.jiotty.connector.slide;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import net.yudichev.jiotty.appliance.Appliance;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.async.backoff.BackOffConfig;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.time.TimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SlideApplianceModuleTest {
    @ParameterizedTest
    @MethodSource
    void test(ExposedKeyModule<SlideService> slideServiceModule) {
        ExposedKeyModule<Appliance> applianceModule = SlideApplianceModule.builder()
                                                                          .setName(literally("Bedroom curtain"))
                                                                          .withRetries(literally(BackOffConfig.builder().build()))
                                                                          .build();
        Injector injector = Guice.createInjector(
                TimeModule.builder().build(),
                ExecutorModule.builder().build(),
                HttpClientFactoryModule.builder().build(),
                slideServiceModule,
                applianceModule);

        assertThat(applianceModule.getExposedKey()).isEqualTo(Key.get(Appliance.class));
        assertThat(injector.getInstance(applianceModule.getExposedKey()).name()).isEqualTo("Bedroom curtain");
    }

    public static Stream<ExposedKeyModule<SlideService>> test() {
        return Stream.of(
                SlideServiceModule.builder()
                                  .setLocalConnection(literally("host"), literally("code"))
                                  .build(),
                SlideServiceModule.builder()
                                  .setLocalConnection(literally("host"), literally("code"))
                                  .withPositionVerification()
                                  .build()
        );
    }

    @Test
    void build_withoutAName_fails() {
        SlideApplianceModule.Builder builder = SlideApplianceModule.builder();

        assertThatThrownBy(builder::build).isInstanceOf(NullPointerException.class).hasMessage("setName is required");
    }
}
