package net.yudichev.jiotty.persistence.recording;

import com.google.inject.Guice;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.adminalerts.AdminAlertService;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class RecordingModuleTest {
    @Mock
    private DataSourceFactory dataSourceFactory;
    @Mock
    private AdminAlertService alertService;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configure(boolean readOnly) {
        var injector = Guice.createInjector(ExecutorModule.builder().build(),
                                            binder -> binder.bind(ApplicationLifecycleControl.class).toInstance(ApplicationLifecycleControl.NOOP),
                                            RecordingModule.builder()
                                                           .withDataSourceFactory(literally(dataSourceFactory))
                                                           .withAdminAlertService(literally(alertService))
                                                           .withReadOnly(readOnly)
                                                           .build());

        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
        assertThat(injector.getInstance(RecordingService.class)).isInstanceOf(RecordingServiceImpl.class);
    }
}
