package net.yudichev.jiotty.connector.octopusenergy;

import com.google.inject.Guice;
import com.google.inject.Injector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import net.yudichev.jiotty.common.time.TimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

class OctopusEnergyModuleTest {
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configure(boolean withMeterRegistry) {
        var builder = OctopusEnergyModule.builder();
        if (withMeterRegistry) {
            builder.withMeterRegistry(literally(new SimpleMeterRegistry()));
        }
        ExposedKeyModule<OctopusEnergy> module = builder.build();
        Injector injector = Guice.createInjector(ExecutorModule.builder().build(),
                                                 TimeModule.builder().build(),
                                                 HttpClientFactoryModule.builder().build(),
                                                 module);

        assertThat(injector.getBinding(module.getExposedKey())).isNotNull();
        assertThat(startedComponents.startAll(injector)).isNotEmpty();
    }
}
