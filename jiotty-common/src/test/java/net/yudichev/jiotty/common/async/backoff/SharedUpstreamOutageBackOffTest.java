package net.yudichev.jiotty.common.async.backoff;

import com.google.inject.AbstractModule;
import com.google.inject.BindingAnnotation;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponentModule;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.lang.MutableReference;
import net.yudichev.jiotty.common.misc.UpstreamGoneException;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static net.yudichev.jiotty.common.async.backoff.SharedUpstreamOutageBackOff.sharedOutageRetryExecutorModule;
import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static org.assertj.core.api.Assertions.assertThat;

class SharedUpstreamOutageBackOffTest {
    private static final Duration INITIAL_BACK_OFF = Duration.ofSeconds(1);

    private final ProgrammableClock clock = new ProgrammableClock();
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @Test
    void sharedOutageRetryExecutorModule_exposesAnnotatedRetryExecutor() {
        ExposedKeyModule<RetryableOperationExecutor> module = createModule();

        assertThat(module.getExposedKey()).isEqualTo(Key.get(RetryableOperationExecutor.class, Dependency.class));
        assertThat(createInjector(module).getInstance(module.getExposedKey())).isNotNull();
    }

    @Test
    void upstreamGoneFailure_isNotRetried() {
        var attempts = new MutableReference<>(0);

        CompletableFuture<String> result = startedRetryExecutor().withBackOffAndRetry("gone operation", () -> {
            attempts.set(attempts.get() + 1);
            return failedFuture(new UpstreamGoneException("gone", new HttpResponseException(GONE_410, "moved")));
        });
        clock.tick();
        clock.advanceTimeAndTick(INITIAL_BACK_OFF);

        assertThat(result).isCompletedExceptionally();
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void transientSharedOutage_isRetried() {
        var attempts = new MutableReference<>(0);

        CompletableFuture<String> result = startedRetryExecutor().withBackOffAndRetry("unavailable operation", () -> {
            attempts.set(attempts.get() + 1);
            return attempts.get() == 1 ? failedFuture(new HttpResponseException(SERVICE_UNAVAILABLE_503, "unavailable")) : completedFuture("ok");
        });
        clock.tick();
        clock.advanceTimeAndTick(INITIAL_BACK_OFF);

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo("ok");
        assertThat(attempts.get()).isEqualTo(2);
    }

    private RetryableOperationExecutor startedRetryExecutor() {
        ExposedKeyModule<RetryableOperationExecutor> module = createModule();
        Injector injector = createInjector(module);
        startedComponents.startAll(injector);
        return injector.getInstance(module.getExposedKey());
    }

    private static ExposedKeyModule<RetryableOperationExecutor> createModule() {
        return sharedOutageRetryExecutorModule("test-api-retry",
                                               Dependency.class,
                                               BackOffConfig.builder().setInitialInterval(INITIAL_BACK_OFF).setRandomizationFactor(0.0).build());
    }

    private Injector createInjector(ExposedKeyModule<RetryableOperationExecutor> module) {
        return Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                bind(ExecutorFactory.class).toInstance(clock);
            }
        }, new BaseLifecycleComponentModule() {
            @Override
            protected void configure() {
                installLifecycleComponentModule(module);
                expose(module.getExposedKey());
            }
        });
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }
}
