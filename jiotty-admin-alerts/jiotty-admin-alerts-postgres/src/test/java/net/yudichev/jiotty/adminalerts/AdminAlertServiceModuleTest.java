package net.yudichev.jiotty.adminalerts;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.time.TimeModule;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class AdminAlertServiceModuleTest {
    @Test
    void configure(@Mock DataSourceFactory dataSourceFactory, @Mock VarStore varStore) {
        var injector = Guice.createInjector(TimeModule.builder().build(),
                                            ExecutorModule.builder().build(),
                                            binder -> {
                                                binder.bind(MeterRegistry.class).toInstance(new SimpleMeterRegistry());
                                                binder.bind(ApplicationLifecycleControl.class).toInstance(ApplicationLifecycleControl.NOOP);
                                            },
                                            AdminAlertServiceModule.builder()
                                                                   .setDataSourceFactory(literally(dataSourceFactory))
                                                                   .setVarStore(literally(varStore))
                                                                   .build());

        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
        assertThat(injector.getInstance(AdminAlertService.class)).isInstanceOf(AdminAlertServiceImpl.class);
    }
}
