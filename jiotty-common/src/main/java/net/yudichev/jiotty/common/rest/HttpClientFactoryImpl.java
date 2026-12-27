package net.yudichev.jiotty.common.rest;

import com.google.common.annotations.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;

public final class HttpClientFactoryImpl implements HttpClientFactory {
    @VisibleForTesting
    static final Duration DEFAULT_HTTP_TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern SERVICE_PATTERN = Pattern.compile("[a-z][a-z0-9_]*");

    /// `null` when the constructor is given no [MeterRegistry], so that the clients record nothing.
    private final @Nullable HttpClientMetrics metrics;

    /// @param meterRegistry the registry of the clients' meters, or empty to build clients that record nothing
    @Inject
    public HttpClientFactoryImpl(Optional<MeterRegistry> meterRegistry) {
        metrics = meterRegistry.map(HttpClientMetrics::new).orElse(null);
    }

    @Override
    public OkHttpClient newClient(String service) {
        return build(service, DEFAULT_HTTP_TIMEOUT, _ -> {}, false);
    }

    @Override
    public OkHttpClient newClient(String service, Duration timeout) {
        return build(service, timeout, _ -> {}, false);
    }

    @Override
    public OkHttpClient newClient(String service, Consumer<? super OkHttpClient.Builder> customiser) {
        return build(service, DEFAULT_HTTP_TIMEOUT, customiser, false);
    }

    @Override
    public OkHttpClient newStreamingClient(String service, Consumer<? super OkHttpClient.Builder> customiser) {
        return build(service, DEFAULT_HTTP_TIMEOUT, customiser, true);
    }

    private OkHttpClient build(String service, Duration timeout, Consumer<? super OkHttpClient.Builder> customiser, boolean streaming) {
        checkArgument(SERVICE_PATTERN.matcher(service).matches(), "service must match %s, but is '%s'", SERVICE_PATTERN, service);
        // OkHttp takes a zero timeout as no timeout.
        checkArgument(timeout.isPositive(), "timeout must be positive, but was %s", timeout);
        var builder = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(timeout)
                .callTimeout(timeout)
                .readTimeout(timeout)
                .writeTimeout(timeout);
        customiser.accept(builder);
        OkHttpClient client = builder.build();
        return metrics == null ? client : metrics.createRecordingClient(client, service, streaming);
    }
}
