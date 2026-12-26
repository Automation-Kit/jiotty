package net.yudichev.jiotty.connector.nest;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.Authenticator;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.function.Consumer;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NestModuleTest {
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient client;
    @Captor
    private ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor;
    private Injector injector;
    private @Nullable NestThermostat thermostat;
    private List<Request> requests;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(eq(NestThermostatImpl.HTTP_SERVICE), customiserCaptor.capture())).thenReturn(client);
        requests = stubCalls(client, _ -> null);
        ExposedKeyModule<NestThermostat> module = NestModule.builder().setAccessToken("token").setDeviceId("device").build();
        injector = Guice.createInjector(module, new AbstractModule() {
            @Override
            protected void configure() {
                bind(HttpClientFactory.class).toInstance(httpClientFactory);
            }
        });
        thermostat = injector.getInstance(module.getExposedKey());
        ((LifecycleComponent) thermostat).start();
    }

    @AfterEach
    void tearDown() {
        if (thermostat != null) {
            ((LifecycleComponent) thermostat).stop();
        }
    }

    @Test
    void module_registersALifecycleComponent() {
        assertThat(injector.findBindingsByType(new TypeLiteral<LifecycleComponent>() {})).isNotEmpty();
    }

    @Test
    void currentMode_requestsTheModeOfTheConfiguredDevice() {
        thermostat.currentMode();

        assertThat(requests).singleElement()
                            .extracting(request -> request.url().toString())
                            .isEqualTo("https://developer-api.nest.com/devices/thermostats/device/hvac_mode");
    }

    @Test
    void unauthorisedRequest_isRepeatedOnceWithTheConfiguredAccessToken() {
        thermostat.currentMode();

        Request repeatedRequest = authenticate(requests.getFirst());

        assertThat(repeatedRequest).isNotNull();
        assertThat(repeatedRequest.header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + "token");
        assertThat(authenticate(repeatedRequest)).isNull();
    }

    /// Passes a 401 response to `request` to the [Authenticator] of the client.
    ///
    /// @return the request that the client sends next, `null` when the client gives up
    private @Nullable Request authenticate(Request request) {
        var builder = new OkHttpClient.Builder();
        customiserCaptor.getValue().accept(builder);
        return getAsUnchecked(() -> builder.build().authenticator().authenticate(null, response(request, UNAUTHORIZED_401, "{}")));
    }
}
