package net.yudichev.jiotty.timeseriescache;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.adminalerts.AdminAlertService;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.time.TimeModule;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class TimeSeriesCacheModuleTest {
    @Test
    void configure(@Mock DataSourceFactory dataSourceFactory, @Mock AdminAlertService alertService) {
        var injector = Guice.createInjector(TimeModule.builder().build(),
                                            ExecutorModule.builder().build(),
                                            binder -> binder.bind(ApplicationLifecycleControl.class).toInstance(ApplicationLifecycleControl.NOOP),
                                            TimeSeriesCacheModule.builder()
                                                                 .setDataSourceFactory(literally(dataSourceFactory))
                                                                 .setAlertService(literally(alertService))
                                                                 .build());

        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
        assertThat(injector.getInstance(TimeSeriesCache.class)).isInstanceOf(TimeSeriesCacheImpl.class);
    }
}
