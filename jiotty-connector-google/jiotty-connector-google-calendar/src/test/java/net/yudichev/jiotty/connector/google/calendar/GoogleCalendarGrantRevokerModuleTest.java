package net.yudichev.jiotty.connector.google.calendar;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.common.time.TimeModule;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import net.yudichev.jiotty.security.StoredGrantRevoker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static net.yudichev.jiotty.common.inject.GuiceUtil.uniqueAnnotation;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forAnnotation;
import static net.yudichev.jiotty.connector.google.calendar.GoogleCalendarModule.BASE_API_NAME;
import static net.yudichev.jiotty.connector.google.calendar.GoogleCalendarModule.SCOPE;
import static net.yudichev.jiotty.security.StoredTokenKeys.tokenKey;
import static org.assertj.core.api.Assertions.assertThat;

class GoogleCalendarGrantRevokerModuleTest {
    private static final String CLIENT_ID = "123-abc.apps.googleusercontent.com";
    private static final String UNREADABLE_TOKEN = "not-a-token";
    private final ProgrammableClock clock = new ProgrammableClock();
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @Test
    void exposesARevokerUnderTheSpecifiedAnnotation() {
        Annotation annotation = uniqueAnnotation();
        ExposedKeyModule<StoredGrantRevoker> module = GoogleCalendarGrantRevokerModule.builder().withAnnotation(forAnnotation(annotation)).build();

        var injector = Guice.createInjector(TimeModule.builder().build(), ExecutorModule.builder().build(), HttpClientFactoryModule.builder().build(), module);

        assertThat(module.getExposedKey()).isEqualTo(Key.get(StoredGrantRevoker.class, annotation));
        assertThat(injector.getInstance(module.getExposedKey())).isNotNull();
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }

    /// An unreadable row is deleted without a request to Google, so the rows a revocation deletes are the rows it matched.
    @Test
    void matchesTheTokensOfTheRequestedScopes() {
        ExposedKeyModule<StoredGrantRevoker> module = GoogleCalendarGrantRevokerModule.builder().build();
        var injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                bind(ExecutorFactory.class).toInstance(clock);
                bind(CurrentDateTimeProvider.class).toInstance(clock);
            }
        }, HttpClientFactoryModule.builder().build(), module);
        startedComponents.startAll(injector);
        var varStore = new InMemoryVarStore();
        String otherScopeKey = tokenKey(BASE_API_NAME, CLIENT_ID, GoogleCalendarScopes.EVENTS_READONLY);
        varStore.saveValueEncrypted(tokenKey(BASE_API_NAME, CLIENT_ID, SCOPE), UNREADABLE_TOKEN);
        varStore.saveValueEncrypted(otherScopeKey, UNREADABLE_TOKEN);

        CompletableFuture<List<StoredGrantRevoker.Result>> revocation = injector.getInstance(module.getExposedKey()).revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedExceptionally();
        assertThat(varStore.keysStartingWith("")).containsExactly(otherScopeKey);
    }
}
