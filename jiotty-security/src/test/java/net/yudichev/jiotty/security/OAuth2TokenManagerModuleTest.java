package net.yudichev.jiotty.security;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;
import net.yudichev.jiotty.common.async.ExecutorModule;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import net.yudichev.jiotty.common.time.TimeModule;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.annotation.Annotation;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static net.yudichev.jiotty.common.inject.GuiceUtil.uniqueAnnotation;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forAnnotation;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static org.assertj.core.api.Assertions.assertThat;

class OAuth2TokenManagerModuleTest {
    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();

    @AfterEach
    void tearDown() {
        closeIfNotNull(startedComponents);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void configures(boolean withLoginUrl) {
        OAuth2TokenManagerModule.Builder builder = OAuth2TokenManagerModule.builder()
                                                                           .setClientId(literally("cid"))
                                                                           .withClientSecret(literally("cs"))
                                                                           .setApiName(literally("Api"))
                                                                           .setTokenUrl(literally("http://token"))
                                                                           .withRevocationUrl(literally("http://revoke"))
                                                                           .setScope(literally("scope"));
        if (withLoginUrl) {
            builder.withLoginUrl(literally("http://login"))
                   .withLoginExtraParams(literally(Map.of("access_type", "offline")));
        }
        var module = builder.build();
        Guice.createInjector(TimeModule.builder().build(),
                             ExecutorModule.builder().build(),
                             HttpClientFactoryModule.builder().build(),
                             new AbstractModule() {
                                 @Override
                                 protected void configure() {
                                     bind(VarStore.class).toInstance(new InMemoryVarStore());
                                 }
                             },
                             module)
             .getBinding(OAuth2TokenManager.class);
    }

    @Test
    void exposesUnderTheSpecifiedAnnotation() {
        Annotation annotation = uniqueAnnotation();
        ExposedKeyModule<OAuth2TokenManager> module = OAuth2TokenManagerModule.builder()
                                                                              .setClientId(literally("cid"))
                                                                              .setApiName(literally("Api"))
                                                                              .setTokenUrl(literally("http://token"))
                                                                              .setScope(literally("scope"))
                                                                              .withAnnotation(forAnnotation(annotation))
                                                                              .build();
        Injector injector = Guice.createInjector(TimeModule.builder().build(),
                                                 ExecutorModule.builder().build(),
                                                 HttpClientFactoryModule.builder().build(),
                                                 new AbstractModule() {
                                                     @Override
                                                     protected void configure() {
                                                         bind(VarStore.class).toInstance(new InMemoryVarStore());
                                                     }
                                                 },
                                                 module);
        assertThat(module.getExposedKey()).isEqualTo(Key.get(OAuth2TokenManager.class, annotation));
        assertThat(injector.getExistingBinding(Key.get(OAuth2TokenManager.class))).isNull();
    }


    /// The executor thread name carries the subject id so concurrent per-user managers stay distinguishable in a shared log and in the executor metrics.
    @ParameterizedTest
    @CsvSource({"user-1, TeslaFleet-user-1-oauth2",
            "'',     TeslaFleet-oauth2"})
    void executorThreadNameCarriesTheSubjectId(String logSubjectId, String expectedThreadName) {
        assertThat(OAuth2TokenManagerModule.executorThreadName("TeslaFleet", logSubjectId)).isEqualTo(expectedThreadName);
    }

    /// The persisted token is keyed by the API name, so a per-user discriminator must never reach the API name. A subject id folded into the API name
    /// silently repoints every stored token at a key that holds nothing. Each user then waits to re-authenticate, and no error is raised anywhere.
    @ParameterizedTest
    @ValueSource(strings = {"", "user-1", "user-2"})
    void storedTokenSurvivesRegardlessOfTheSubjectId(String subjectId) {
        var varStore = new InMemoryVarStore();
        var token = OauthAccessToken.of("stored-at", "stored-rt", Instant.now().plusSeconds(1800));
        varStore.saveValueEncrypted(OAuth2Tokens.tokenKey("Api", "cid", "scope"), token);
        ExposedKeyModule<OAuth2TokenManager> module = OAuth2TokenManagerModule.builder()
                                                                              .setClientId(literally("cid"))
                                                                              .setApiName(literally("Api"))
                                                                              .setTokenUrl(literally("http://token"))
                                                                              .setScope(literally("scope"))
                                                                              .withLogSubjectId(literally(subjectId))
                                                                              .withVarStore(literally(varStore))
                                                                              .withAnnotation(forAnnotation(uniqueAnnotation()))
                                                                              .build();

        // Reaching Success means the manager found and loaded the persisted token; a subject id folded into the API name would key it elsewhere and leave the
        // manager waiting for a login that never comes.
        OAuth2TokenManager manager = startManager(module);

        // The manager's executor delivers the state, so the test waits for the state through a future.
        var successState = new CompletableFuture<AuthState.Success>();
        try (var _ = manager.subscribeToAccessTokenState(state -> {
            if (state instanceof AuthState.Success success) {
                successState.complete(success);
            }
        })) {
            assertThat(successState).succeedsWithin(Duration.ofSeconds(5))
                                    .satisfies(success -> assertThat(success.authInfo()).isEqualTo("stored-at"));
        }
    }

    /// A login pending at construction means that a call of [OAuth2TokenManager#onNewAuthCode] follows the start. A start with no stored token must
    /// therefore publish a transient in-progress state. A permanent not-authenticated failure would report the credentials as rejected.
    @Test
    void loginPendingStartWithNoStoredToken_publishesTransientAwaitingLoginState() {
        ExposedKeyModule<OAuth2TokenManager> module = OAuth2TokenManagerModule.builder()
                                                                              .setClientId(literally("cid"))
                                                                              .setApiName(literally("Api"))
                                                                              .setTokenUrl(literally("http://token"))
                                                                              .setScope(literally("scope"))
                                                                              .withVarStore(literally(new InMemoryVarStore()))
                                                                              .withLoginPending(literally(true))
                                                                              .withAnnotation(forAnnotation(uniqueAnnotation()))
                                                                              .build();
        OAuth2TokenManager manager = startManager(module);

        // The manager's executor delivers the state, so the test waits for the state through a future.
        var observedAuthState = new CompletableFuture<AuthState>();
        try (var _ = manager.subscribeToAccessTokenState(observedAuthState::complete)) {
            assertThat(observedAuthState).succeedsWithin(Duration.ofSeconds(5))
                                         .isInstanceOfSatisfying(AuthState.TransientFailure.class,
                                                                 failure -> assertThat(failure.description()).isEqualTo("awaiting login"));
        }
    }

    /// Starts every component of an injector built from `module`. [#tearDown] stops the components.
    ///
    /// @return the manager that `module` exposes
    private OAuth2TokenManager startManager(ExposedKeyModule<OAuth2TokenManager> module) {
        Injector injector = Guice.createInjector(TimeModule.builder().build(),
                                                 ExecutorModule.builder().build(),
                                                 HttpClientFactoryModule.builder().build(),
                                                 module);
        startedComponents.startAll(injector);
        return injector.getInstance(module.getExposedKey());
    }

    @Test
    void configuresPublicClientWithoutSecret() {
        var module = OAuth2TokenManagerModule.builder()
                                             .setClientId(literally("cid"))
                                             .setApiName(literally("Api"))
                                             .setTokenUrl(literally("http://token"))
                                             .setScope(literally("scope"))
                                             .build();
        Guice.createInjector(TimeModule.builder().build(),
                             ExecutorModule.builder().build(),
                             HttpClientFactoryModule.builder().build(),
                             new AbstractModule() {
                                 @Override
                                 protected void configure() {
                                     bind(VarStore.class).toInstance(new InMemoryVarStore());
                                 }
                             },
                             module)
             .getBinding(OAuth2TokenManager.class);
    }
}
