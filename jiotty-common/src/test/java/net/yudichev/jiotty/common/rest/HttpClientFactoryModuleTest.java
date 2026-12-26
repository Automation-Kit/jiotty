package net.yudichev.jiotty.common.rest;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static org.assertj.core.api.Assertions.assertThat;

class HttpClientFactoryModuleTest {
    private final ExposedKeyModule<HttpClientFactory> module = HttpClientFactoryModule.builder().build();
    /// The client of the test, shut down after it; `null` in a test that builds none.
    private @Nullable OkHttpClient client;

    @AfterEach
    void tearDown() {
        if (client != null) {
            RestClients.shutdown(client);
        }
    }

    @Test
    void withoutMeterRegistry_exposesAFactory() {
        Injector injector = Guice.createInjector(module);

        OkHttpClient newClient = injector.getInstance(module.getExposedKey()).newClient("test");
        client = newClient;

        assertThat(newClient).isNotNull();
    }

    @Test
    void withMeterRegistry_exposesAFactoryWhoseClientsRecordInTheRegistry() throws IOException {
        var meterRegistry = new SimpleMeterRegistry();
        Injector injector = Guice.createInjector(module, new AbstractModule() {
            @Override
            protected void configure() {
                bind(MeterRegistry.class).toInstance(meterRegistry);
            }
        });

        try (LoopbackHttpServer server = LoopbackHttpServer.start().addStatusHandler("/", OK_200)) {
            OkHttpClient newClient = injector.getInstance(module.getExposedKey()).newClient("test");
            client = newClient;
            try (Response response = newClient.newCall(new Request.Builder().url(server.url("/")).build()).execute()) {
                assertThat(response.code()).isEqualTo(OK_200);
            }
        }

        assertThat(meterRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timer().count()).isEqualTo(1);
    }
}
