package net.yudichev.jiotty.process;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.inject.BaseExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.inject.SpecifiedAnnotation;
import net.yudichev.jiotty.common.keystore.KeyStoreAccess;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.common.time.TimeProvider;
import net.yudichev.jiotty.logging.LoggingLevelConfigurator;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.db.DbConnectionConfig;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import net.yudichev.jiotty.process.Bindings.ProcessApplication;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Paths;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static net.yudichev.jiotty.common.inject.GuiceUtil.uniqueAnnotation;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forAnnotation;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forNoAnnotation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InitModuleTest {
    private static final Module LIFECYCLE_CONTROL = new AbstractModule() {
        @Override
        protected void configure() {
            // Provided by Application at runtime; MetricsModule's lifecycle components need it bound.
            bind(ApplicationLifecycleControl.class).toInstance(ApplicationLifecycleControl.NOOP);
            // Bound by AppStarter for the process's own application; AppManager escalates the app's panic to it.
            bind(ApplicationLifecycleControl.class).annotatedWith(ProcessApplication.class).toInstance(ApplicationLifecycleControl.NOOP);
        }
    };

    /// The client of the test, shut down after it; `null` in a test that builds none.
    private @Nullable OkHttpClient client;

    @AfterEach
    void tearDown() {
        if (client != null) {
            RestClients.shutdown(client);
        }
    }

    /// A path backs the var store with a file; the database backs it otherwise. Both wire the same [VarStore] key.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void configure(boolean fileBackedVarStore) {
        InitModule.Builder builder = baseBuilder();
        if (fileBackedVarStore) {
            builder.withVarStorePath(literally(Paths.get(".")));
        }
        Injector injector = Guice.createInjector(builder.build(), LIFECYCLE_CONTROL);
        assertThat(injector.findBindingsByType(new TypeLiteral<VarStore>() {})).isNotEmpty();
        assertThat(injector.findBindingsByType(new TypeLiteral<DataSourceFactory>() {})).isNotEmpty();
        assertThat(injector.findBindingsByType(new TypeLiteral<KeyStoreAccess>() {})).isNotEmpty();
        assertThat(injector.findBindingsByType(new TypeLiteral<LoggingLevelConfigurator>() {})).isNotEmpty();
        assertThat(injector.findBindingsByType(new TypeLiteral<HttpClientFactory>() {})).isNotEmpty();
    }

    @Test
    void withMetricsInstallsMetricsModuleAtRoot() {
        int withoutMetrics = lifecycleComponentCount(baseBuilder());
        int withMetrics = lifecycleComponentCount(baseBuilder().withMetrics("test-app"));
        // Enabling metrics installs MetricsModule at the root injector, adding its lifecycle components there.
        assertThat(withMetrics).isGreaterThan(withoutMetrics);
    }

    /// Checks that a client built by the root [HttpClientFactory] has an interceptor exactly when metrics are enabled. The interceptor records the calls.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void httpClientFactory_installsAnInterceptorOnlyWithMetrics(boolean withMetrics) {
        InitModule.Builder builder = baseBuilder();
        if (withMetrics) {
            builder.withMetrics("test-app");
        }
        OkHttpClient newClient = Guice.createInjector(builder.build(), LIFECYCLE_CONTROL).getInstance(HttpClientFactory.class).newClient("test");
        client = newClient;

        assertThat(newClient.interceptors().isEmpty()).isEqualTo(!withMetrics);
    }

    @Test
    void theRealClockIsTheDefault() {
        Injector injector = Guice.createInjector(baseBuilder().build(), LIFECYCLE_CONTROL);
        assertThat(injector.getInstance(CurrentDateTimeProvider.class)).isInstanceOf(TimeProvider.class);
    }

    @Test
    void withTimeModuleBindsTheGivenClockAtRoot() {
        var clock = new TimeProvider();
        Injector injector = Guice.createInjector(baseBuilder().withTimeModule(new FixedClockModule(clock, forNoAnnotation())).build(), LIFECYCLE_CONTROL);
        assertThat(injector.getInstance(CurrentDateTimeProvider.class)).isSameAs(clock);
    }

    @Test
    void refusesATimeModuleExposingAnAnnotatedClock() {
        InitModule.Builder builder = baseBuilder().withTimeModule(new FixedClockModule(new TimeProvider(), forAnnotation(uniqueAnnotation())));
        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class)
                                          .hasMessageContaining("unannotated CurrentDateTimeProvider");
    }

    private static int lifecycleComponentCount(InitModule.Builder builder) {
        return Guice.createInjector(builder.build(), LIFECYCLE_CONTROL).findBindingsByType(new TypeLiteral<LifecycleComponent>() {}).size();
    }

    private static InitModule.Builder baseBuilder() {
        return InitModule.builder()
                         .setPathToKeystore(literally(Paths.get(",")))
                         .setKeystorePass(literally("pass"))
                         .setDbConnectionConfig(DbConnectionConfig.builder()
                                                                  .setHost("H")
                                                                  .setPort(13)
                                                                  .setUsername("user")
                                                                  .setPasswordSpec(literally("pass"))
                                                                  .setDbName("dbNamt")
                                                                  .build())
                         .setAppModuleFactory(_ -> new AbstractModule() {});
    }

    private static final class FixedClockModule extends BaseExposedKeyModule<CurrentDateTimeProvider> {
        private final CurrentDateTimeProvider clock;

        FixedClockModule(CurrentDateTimeProvider clock, SpecifiedAnnotation specifiedAnnotation) {
            super(specifiedAnnotation);
            this.clock = checkNotNull(clock);
        }

        @Override
        protected void configure() {
            bind(exposedKey).toInstance(clock);
            expose(exposedKey);
        }
    }
}
