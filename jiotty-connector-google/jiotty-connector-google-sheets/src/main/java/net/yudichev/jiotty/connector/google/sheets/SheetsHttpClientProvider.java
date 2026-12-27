package net.yudichev.jiotty.connector.google.sheets;

import com.google.common.annotations.VisibleForTesting;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;

import static com.google.common.base.Preconditions.checkNotNull;

final class SheetsHttpClientProvider implements Provider<OkHttpClient> {
    @VisibleForTesting
    static final String HTTP_SERVICE = "google_sheets";

    private final HttpClientFactory httpClientFactory;

    @Inject
    public SheetsHttpClientProvider(HttpClientFactory httpClientFactory) {
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    public OkHttpClient get() {
        // Google Sheets PDF export responds with a 307 redirect to googleusercontent.com.
        return httpClientFactory.newClient(HTTP_SERVICE, builder -> builder.followRedirects(true));
    }
}
