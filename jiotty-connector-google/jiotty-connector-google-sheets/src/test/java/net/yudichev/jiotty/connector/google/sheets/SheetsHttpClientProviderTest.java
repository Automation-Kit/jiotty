package net.yudichev.jiotty.connector.google.sheets;

import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SheetsHttpClientProviderTest {
    @Test
    void get_createsTheHttpClientOfTheGoogleSheetsService(@Mock HttpClientFactory httpClientFactory, @Mock OkHttpClient client) {
        when(httpClientFactory.newClient(SheetsHttpClientProvider.HTTP_SERVICE)).thenReturn(client);

        assertThat(new SheetsHttpClientProvider(httpClientFactory).get()).isSameAs(client);
    }
}
