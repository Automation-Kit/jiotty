package net.yudichev.jiotty.appliance;

import com.google.inject.AbstractModule;
import com.google.inject.BindingAnnotation;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.backoff.BackOffConfig;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static net.yudichev.jiotty.appliance.PowerCommand.ON;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forNoAnnotation;
import static net.yudichev.jiotty.common.lang.CompletableFutures.completedFuture;
import static net.yudichev.jiotty.common.lang.CompletableFutures.failure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ApplianceModuleTest {
    private static final Duration INITIAL_BACK_OFF = Duration.ofSeconds(1);

    private final ProgrammableClock clock = new ProgrammableClock();
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();
    @Mock
    private Appliance delegate;
    private Appliance appliance;

    @BeforeEach
    void setUp() {
        var module = new TestApplianceModule(delegate);
        Injector injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                bind(ExecutorFactory.class).toInstance(clock);
            }
        }, module);
        assertThat(startedComponents.startAll(injector)).isNotEmpty();
        appliance = injector.getInstance(module.getExposedKey());
    }

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @Test
    void retriesAFailedCommand() {
        doReturn(failure(new RuntimeException("slide unreachable")), completedFuture()).when(delegate).execute(ON);

        CompletableFuture<?> result = appliance.execute(ON);
        clock.tick();
        clock.advanceTimeAndTick(INITIAL_BACK_OFF);

        assertThat(result).succeedsWithin(Duration.ZERO);
        verify(delegate, times(2)).execute(ON);
    }

    @Test
    void failsACancelledCommandWithoutRetrying() {
        doReturn(failure(new CancellationException("superseded"))).when(delegate).execute(ON);

        CompletableFuture<?> result = appliance.execute(ON);
        clock.tick();
        clock.advanceTimeAndTick(INITIAL_BACK_OFF);

        assertThat(result).isCompletedExceptionally();
        verify(delegate).execute(ON);
    }

    private static final class TestApplianceModule extends ApplianceModule {
        private final Appliance delegate;

        TestApplianceModule(Appliance delegate) {
            super(forNoAnnotation(), literally(BackOffConfig.builder().setInitialInterval(INITIAL_BACK_OFF).setRandomizationFactor(0.0).build()));
            this.delegate = checkNotNull(delegate);
        }

        @Override
        protected Key<? extends Appliance> configureDependencies() {
            bind(Appliance.class).annotatedWith(Delegate.class).toInstance(delegate);
            return Key.get(Appliance.class, Delegate.class);
        }
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    private @interface Delegate {
    }
}
