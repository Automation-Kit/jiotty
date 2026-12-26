package net.yudichev.jiotty.connector.world.sun;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.reflect.TypeToken;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.geo.LatLon;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.CompletableFuture;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.rest.RestClients.DEFAULT_CALL_RETRY_COUNT;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;

public final class SunriseSunsetTimesImpl extends BaseLifecycleComponent implements SunriseSunsetTimes {
    @VisibleForTesting
    static final String HTTP_SERVICE = "sunrise_sunset";
    @VisibleForTesting
    static final String OK_STATUS = "OK";
    @VisibleForTesting
    static final HttpUrl API_URL = HttpUrl.get("https://api.sunrise-sunset.org/json");

    private static final Logger logger = LogManager.getLogger(SunriseSunsetTimesImpl.class);

    /// Stands in for a request's URL in log lines and failure messages, because the query carries the location.
    private static final StringFormattable LOGGABLE_URL = appendable -> Append.to(appendable, API_URL.toString());
    private static final TypeToken<SunriseSunsetResponse> RESPONSE_TYPE = TypeToken.of(SunriseSunsetResponse.class);

    private final HttpClientFactory httpClientFactory;
    private OkHttpClient client;

    @Inject
    public SunriseSunsetTimesImpl(HttpClientFactory httpClientFactory) {
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    protected void doStart() {
        client = httpClientFactory.newClient(HTTP_SERVICE);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdown(client));
    }

    @Override
    public CompletableFuture<SunriseSunsetData> getCurrentSunriseSunset(LatLon worldCoordinates) {
        return executeWhileStarted(() -> {
            Request request = new Request.Builder().url(API_URL.newBuilder()
                                                               .addQueryParameter("lat", Double.toString(worldCoordinates.lat()))
                                                               .addQueryParameter("lng", Double.toString(worldCoordinates.lon()))
                                                               .addQueryParameter("formatted", "0")
                                                               .build())
                                                   .get()
                                                   .build();
            return call(client.newCall(request), RESPONSE_TYPE, DEFAULT_CALL_RETRY_COUNT, LOGGABLE_URL)
                    .thenApply(response -> {
                        if (!OK_STATUS.equals(response.status())) {
                            throw new RuntimeException("status not OK in response " + response);
                        }
                        return response.results().orElseThrow(() -> new RuntimeException("no results in response " + response));
                    });
        });
    }
}
