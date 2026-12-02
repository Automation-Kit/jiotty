package net.yudichev.jiotty.connector.octopusenergy;

import com.google.inject.Guice;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import net.yudichev.jiotty.common.time.TimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OctopusEnergyModuleTest {
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @Test
    void configure() {
        var module = OctopusEnergyModule.builder().build();
        var injector = Guice.createInjector(ExecutorModule.builder().build(), TimeModule.builder().build(), module);

        assertThat(injector.getBinding(module.getExposedKey())).isNotNull();
        assertThat(startedComponents.startAll(injector)).isNotEmpty();
    }
}
