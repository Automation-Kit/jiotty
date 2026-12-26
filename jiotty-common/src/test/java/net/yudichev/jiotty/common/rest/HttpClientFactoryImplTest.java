package net.yudichev.jiotty.common.rest;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;

import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.rest.HttpClientFactoryImpl.DEFAULT_HTTP_TIMEOUT;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpClientAssertions.assertGivesUpAfter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpClientFactoryImplTest {
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final HttpClientFactory meteredFactory = new HttpClientFactoryImpl(Optional.of(meterRegistry));
    /// The client of the test, shut down after it; `null` in a test that builds none.
    private @Nullable OkHttpClient client;
    /// The server of the test, closed after it; `null` in a test that starts none.
    private @Nullable LoopbackHttpServer server;

    @AfterEach
    void tearDown() {
        if (client != null) {
            RestClients.shutdown(client);
        }
        closeIfNotNull(server);
    }

    @Test
    void newClient_givesUpAfterTheDefaultTimeout() {
        OkHttpClient newClient = meteredFactory.newClient("test");
        client = newClient;

        assertGivesUpAfter(newClient, DEFAULT_HTTP_TIMEOUT);
    }

    @Test
    void newClient_withTimeout_setsTheConnectReadWriteAndCallTimeouts() {
        Duration timeout = Duration.ofSeconds(7);

        OkHttpClient newClient = meteredFactory.newClient("test", timeout);
        client = newClient;

        assertGivesUpAfter(newClient, timeout);
    }

    @Test
    void newClient_followsRedirects() {
        OkHttpClient newClient = meteredFactory.newClient("test");
        client = newClient;

        assertThat(newClient.followRedirects()).isTrue();
        assertThat(newClient.followSslRedirects()).isTrue();
    }

    @Test
    void newClient_withCustomiser_appliesTheCustomiserAfterTheDefaults() {
        OkHttpClient newClient = meteredFactory.newClient("test", builder -> builder.followRedirects(false));
        client = newClient;

        assertThat(newClient.followRedirects()).isFalse();
        assertGivesUpAfter(newClient, DEFAULT_HTTP_TIMEOUT);
    }

    @Test
    void newClient_withoutMeterRegistry_installsNoInterceptor() {
        OkHttpClient newClient = new HttpClientFactoryImpl(Optional.empty()).newClient("test");
        client = newClient;

        assertThat(newClient.interceptors()).isEmpty();
        assertThat(newClient.networkInterceptors()).isEmpty();
    }

    @Test
    void newClient_withMeterRegistry_timesEachCall() throws IOException {
        LoopbackHttpServer startedServer = startOkServer();
        OkHttpClient newClient = meteredFactory.newClient("test");
        client = newClient;

        callOnce(newClient, startedServer);

        assertThat(meterRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timer().count()).isEqualTo(1);
    }

    /// A connector derives a client to add an interceptor or a timeout for some of the connector's requests.
    @Test
    void newClient_clientDerivedFromIt_timesEachCallOnce() throws IOException {
        LoopbackHttpServer startedServer = startOkServer();
        OkHttpClient newClient = meteredFactory.newClient("test");
        client = newClient;

        callOnce(newClient.newBuilder().addInterceptor(chain -> chain.proceed(chain.request())).build(), startedServer);

        assertThat(meterRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timer().count()).isEqualTo(1);
    }

    @Test
    void newStreamingClient_appliesTheDefaultsAndTheCustomiser() {
        OkHttpClient newClient = meteredFactory.newStreamingClient("test", builder -> builder.followSslRedirects(false));
        client = newClient;

        assertThat(newClient.followSslRedirects()).isFalse();
        assertGivesUpAfter(newClient, DEFAULT_HTTP_TIMEOUT);
    }

    @Test
    void newClient_serviceNotLowerSnakeCase_isRejected() {
        assertThatThrownBy(() -> meteredFactory.newClient("Bad-Service")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Bad-Service");
        assertThatThrownBy(() -> meteredFactory.newClient("1st")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void newClient_timeoutNotPositive_isRejected(int seconds) {
        Duration timeout = Duration.ofSeconds(seconds);

        assertThatThrownBy(() -> meteredFactory.newClient("test", timeout)).isInstanceOf(IllegalArgumentException.class)
                                                                           .hasMessageContaining(timeout.toString());
    }

    private LoopbackHttpServer startOkServer() {
        LoopbackHttpServer startedServer = LoopbackHttpServer.start().addStatusHandler("/", OK_200);
        server = startedServer;
        return startedServer;
    }

    private static void callOnce(OkHttpClient client, LoopbackHttpServer server) throws IOException {
        try (Response response = client.newCall(new Request.Builder().url(server.url("/")).build()).execute()) {
            assertThat(response.code()).isEqualTo(OK_200);
        }
    }
}
