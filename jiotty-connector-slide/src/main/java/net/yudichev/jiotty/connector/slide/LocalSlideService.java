package net.yudichev.jiotty.connector.slide;

import com.burgstaller.okhttp.AuthenticationCacheInterceptor;
import com.burgstaller.okhttp.CachingAuthenticatorDecorator;
import com.burgstaller.okhttp.digest.CachingAuthenticator;
import com.burgstaller.okhttp.digest.Credentials;
import com.burgstaller.okhttp.digest.DigestAuthenticator;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.reflect.TypeToken;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.connector.slide.SlideServiceModule.DeviceHost;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.function.Function.identity;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.Json.object;
import static net.yudichev.jiotty.common.rest.ContentTypes.CONTENT_TYPE_JSON;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;

public final class LocalSlideService extends BaseLifecycleComponent implements SlideService {
    @VisibleForTesting
    static final String HTTP_SERVICE = "slide_local";
    @VisibleForTesting
    static final String GET_INFO_PATH = "/rpc/Slide.GetInfo";
    @VisibleForTesting
    static final String SET_POS_PATH = "/rpc/Slide.SetPos";

    private static final Logger logger = LogManager.getLogger(LocalSlideService.class);

    private static final MediaType JSON = MediaType.get(CONTENT_TYPE_JSON);
    private static final TypeToken<SlideInfo> INFO_TYPE = TypeToken.of(SlideInfo.class);
    private static final TypeToken<LocalSlideResponse> RESPONSE_TYPE = TypeToken.of(LocalSlideResponse.class);

    private final String deviceHost;
    private final Request getInfoRequest;
    private final HttpUrl setPosUrl;
    private final String deviceCode;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient client;

    @Inject
    public LocalSlideService(@DeviceHost String deviceHost, @DeviceCode String deviceCode, HttpClientFactory httpClientFactory) {
        this.deviceHost = checkNotNull(deviceHost);
        String baseUrl = "http://" + deviceHost;
        getInfoRequest = new Request.Builder().url(baseUrl + GET_INFO_PATH).get().build();
        setPosUrl = HttpUrl.get(baseUrl + SET_POS_PATH);
        this.deviceCode = checkNotNull(deviceCode);
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    protected void doStart() {
        Map<String, CachingAuthenticator> authCache = new ConcurrentHashMap<>();
        var authenticator = new DigestAuthenticator(new Credentials("user", deviceCode));
        client = httpClientFactory.newClient(HTTP_SERVICE, builder -> builder
                .authenticator(new CachingAuthenticatorDecorator(authenticator, authCache))
                .addInterceptor(new AuthenticationCacheInterceptor(authCache)));
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdown(client));
    }

    @Override
    public CompletableFuture<SlideInfo> getSlideInfo(Executor executor) {
        return executeWhileStarted(() -> {
            logger.debug("[{}] Getting slide info", deviceHost);
            return call(client.newCall(getInfoRequest), INFO_TYPE).thenApplyAsync(identity(), executor);
        });
    }

    @Override
    public CompletableFuture<Void> setSlidePosition(double position, Executor executor) {
        return executeWhileStarted(() -> {
            logger.debug("[{}] Setting position to {}", deviceHost, position);
            Request request = new Request.Builder()
                    .url(setPosUrl)
                    .post(RequestBody.create(object().put("pos", position).toString(), JSON))
                    .build();
            return call(client.newCall(request), RESPONSE_TYPE).thenAcceptAsync(LocalSlideService::verifySuccess, executor);
        });
    }

    private static void verifySuccess(LocalSlideResponse response) {
        response.response().ifPresent(message -> {
            if (!"success".equals(message)) {
                throw new RuntimeException("Failed to set slide position: " + message);
            }
        });
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface DeviceCode {
    }
}
