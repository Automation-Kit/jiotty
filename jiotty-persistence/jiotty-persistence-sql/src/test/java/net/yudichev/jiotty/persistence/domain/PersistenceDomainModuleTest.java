package net.yudichev.jiotty.persistence.domain;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import org.junit.jupiter.api.Test;

import static net.yudichev.jiotty.common.inject.BindingSpec.boundTo;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

class PersistenceDomainModuleTest {
    @Test
    void configure() {
        var injector = Guice.createInjector(ExecutorModule.builder().build(),
                                            binder -> {
                                                binder.bind(DataSourceFactory.class).toInstance(() -> {
                                                    throw new UnsupportedOperationException("no pool in a wiring test");
                                                });
                                                binder.bind(SchedulingExecutor.class).toProvider(() -> {
                                                    throw new UnsupportedOperationException("no executor in a wiring test");
                                                });
                                                binder.bind(ApplicationLifecycleControl.class).toInstance(ApplicationLifecycleControl.NOOP);
                                            },
                                            PersistenceDomainModule.builder()
                                                                   .setDataSourceFactory(boundTo(DataSourceFactory.class))
                                                                   .setExecutor(boundTo(SchedulingExecutor.class))
                                                                   .setPoolName(literally("test-pool"))
                                                                   .build());

        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
        assertThat(injector.getInstance(PersistenceDomainService.class)).isInstanceOf(PersistenceDomainServiceImpl.class);
    }
}
