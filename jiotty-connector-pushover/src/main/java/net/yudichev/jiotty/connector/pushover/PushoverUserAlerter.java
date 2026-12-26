package net.yudichev.jiotty.connector.pushover;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.annotations.VisibleForTesting;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.TimeUnit.MINUTES;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.CompletableFutures.logErrorOnFailure;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;

public final class PushoverUserAlerter extends BaseLifecycleComponent implements UserAlerter {
    @VisibleForTesting
    static final String HTTP_SERVICE = "pushover";

    private static final Logger logger = LogManager.getLogger(PushoverUserAlerter.class);

    private final String apiToken;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient httpClient;

    @Inject
    public PushoverUserAlerter(@ApiToken String apiToken, HttpClientFactory httpClientFactory) {
        this.apiToken = checkNotNull(apiToken);
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    protected void doStart() {
        httpClient = httpClientFactory.newClient(HTTP_SERVICE);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdown(httpClient));
    }

    @Override
    public void sendAlert(User user, MessagePriority priority, String text) {
        whenStartedAndNotLifecycling(() -> {
            var bodyBuilder = new FormBody.Builder()
                    .add("token", apiToken)
                    .add("user", user.token())
                    .add("message", text)
                    .add("sound", "updown")
                    .add("priority", String.valueOf(priority.priority()));
            if (priority == MessagePriority.EMERGENCY) {
                bodyBuilder.add("retry", "30")
                           .add("expire", String.valueOf(MINUTES.toSeconds(5)));
            }
            Request request = new Request.Builder()
                    .url("https://api.pushover.net/1/messages.json")
                    .post(bodyBuilder.build())
                    .build();
            call(httpClient.newCall(request), JsonNode.class)
                    .whenComplete(logErrorOnFailure(logger, "Failed sending alert"));
        });
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface ApiToken {
    }
}
