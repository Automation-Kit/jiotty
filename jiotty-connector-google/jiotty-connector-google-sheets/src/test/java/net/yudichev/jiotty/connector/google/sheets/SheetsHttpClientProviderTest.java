package net.yudichev.jiotty.connector.google.sheets;

import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SheetsHttpClientProviderTest {
    @Test
    void get_createsTheHttpClientOfTheGoogleSheetsService(@Mock HttpClientFactory httpClientFactory, @Mock OkHttpClient client) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor = ArgumentCaptor.forClass(Consumer.class);
        when(httpClientFactory.newClient(eq(SheetsHttpClientProvider.HTTP_SERVICE), customiserCaptor.capture())).thenReturn(client);

        assertThat(new SheetsHttpClientProvider(httpClientFactory).get()).isSameAs(client);

        var builder = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false);
        customiserCaptor.getValue().accept(builder);
        OkHttpClient configured = builder.build();
        assertThat(configured.followRedirects()).isTrue();
        assertThat(configured.followSslRedirects()).isFalse();
    }
}
