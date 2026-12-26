package net.yudichev.jiotty.connector.tplinksmartplug;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import com.google.common.reflect.TypeToken;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.appliance.Appliance;
import net.yudichev.jiotty.appliance.Command;
import net.yudichev.jiotty.appliance.CommandMeta;
import net.yudichev.jiotty.appliance.PowerCommand;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.backoff.RetryableOperationExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;
import static java.util.function.Function.identity;
import static net.yudichev.jiotty.appliance.PowerCommand.OFF;
import static net.yudichev.jiotty.appliance.PowerCommand.ON;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessageFormattable;
import static net.yudichev.jiotty.common.lang.Json.object;
import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;
import static net.yudichev.jiotty.common.rest.ContentTypes.CONTENT_TYPE_JSON;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.getRequiredNode;
import static net.yudichev.jiotty.common.rest.RestClients.getRequiredNodeInt;
import static net.yudichev.jiotty.common.rest.RestClients.getRequiredNodeString;
import static net.yudichev.jiotty.common.rest.RestClients.shutdownNow;
import static net.yudichev.jiotty.connector.tplinksmartplug.Bindings.Dependency;
import static net.yudichev.jiotty.connector.tplinksmartplug.Bindings.Name;

final class CloudTpLinkSmartPlug extends BaseLifecycleComponent implements Appliance {
    @VisibleForTesting
    static final String HTTP_SERVICE = "tplink_cloud";

    private static final Logger logger = LogManager.getLogger(CloudTpLinkSmartPlug.class);

    private static final HttpUrl API_URL = HttpUrl.get("https://eu-wap.tplinkcloud.com");
    /// Stands in for a request's URL in log lines and failure messages, because the query carries the token.
    private static final StringFormattable LOGGABLE_URL = appendable -> Append.to(appendable, API_URL.toString());
    private static final MediaType JSON = MediaType.get(CONTENT_TYPE_JSON);
    private static final TypeToken<JsonNode> RESPONSE_TYPE = TypeToken.of(JsonNode.class);
    private static final Map<Command<?>, Integer> COMMAND_TO_STATE = ImmutableMap.of(
            ON, 1,
            OFF, 0
    );

    private final String username;
    private final String password;
    private final String termId;
    private final String deviceId;
    private final String name;
    private final ExecutorFactory executorFactory;
    private final RetryableOperationExecutor retryableOperationExecutor;
    private final HttpClientFactory httpClientFactory;

    private OkHttpClient httpClient;
    private SchedulingExecutor executor;
    /// The outcome of the command issued last. Each command starts when the command before it has completed, so the plug ends in the state of the command
    /// issued last.
    private CompletableFuture<?> lastCommandOutcome = completedFuture(null);
    /// The token that the last successful login returned. `null` until the first command logs in, and from the start of each later login until that login
    /// succeeds.
    private @Nullable String token;

    @Inject
    public CloudTpLinkSmartPlug(@Username String username,
                                @Password String password,
                                @TermId String termId,
                                @DeviceId String deviceId,
                                @Name String name,
                                @Dependency RetryableOperationExecutor retryableOperationExecutor,
                                ExecutorFactory executorFactory,
                                HttpClientFactory httpClientFactory) {
        this.username = checkNotNull(username);
        this.password = checkNotNull(password);
        this.termId = checkNotNull(termId);
        this.deviceId = checkNotNull(deviceId);
        this.name = checkNotNull(name);
        this.retryableOperationExecutor = checkNotNull(retryableOperationExecutor);
        this.executorFactory = checkNotNull(executorFactory);
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    protected void doStart() {
        ExecutorService clientExecutor = newSingleThreadScheduledExecutor(new ThreadFactoryBuilder()
                                                                                  .setNameFormat(name + "-%d")
                                                                                  .setDaemon(true)
                                                                                  .build());
        httpClient = httpClientFactory.newClient(HTTP_SERVICE, builder -> builder.dispatcher(new Dispatcher(clientExecutor)));
        executor = executorFactory.createSingleThreadedSchedulingExecutor("tp-link-plug-" + name);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, executor, () -> shutdownNow(httpClient));
    }

    @Override
    public Set<CommandMeta<?>> getAllSupportedCommandMetadata() {
        return PowerCommand.allPowerCommandMetas();
    }

    @Override
    public CompletableFuture<?> execute(Command<?> command) {
        return submitWhileStarted(operation -> executor.submit(operation::get).thenCompose(identity()),
                                  () -> {
                                      int state = command.acceptOrFail((PowerCommand.Visitor<Integer>) COMMAND_TO_STATE::get);
                                      CompletableFuture<Void> outcome = lastCommandOutcome.handleAsync((_, _) -> setStateLoggingInIfNeeded(state), executor)
                                                                                          .thenCompose(identity())
                                                                                          .thenRun(() -> logger.info("[{}] Executed {}", name, command));
                                      lastCommandOutcome = outcome;
                                      return outcome;
                                  });
    }

    private CompletableFuture<Void> setStateLoggingInIfNeeded(int state) {
        if (token == null) {
            return logInAndSetState(state);
        }
        return setState(token, state).exceptionallyComposeAsync(e -> {
            // TP-Link documents no list of its error codes, so any rejection may mean that the token has expired.
            if (findInCausalChain(e, CloudRejectionException.class).isEmpty()) {
                return failedFuture(e);
            }
            logger.info("[{}] Logging in again after a rejected command: {}", name, humanReadableMessageFormattable(e));
            return logInAndSetState(state);
        }, executor);
    }

    private CompletableFuture<Void> logInAndSetState(int state) {
        token = null;
        return retryableOperationExecutor.withBackOffAndRetry("obtain token for plug " + name, this::logIn)
                                         .thenComposeAsync(newToken -> {
                                             logger.info("[{}] Obtained token", name);
                                             token = newToken;
                                             return setState(newToken, state);
                                         }, executor);
    }

    private CompletableFuture<String> logIn() {
        return post(API_URL, object()
                .put("method", "login")
                .set("params", object()
                        .put("appType", "Kasa_Android")
                        .put("cloudUserName", username)
                        .put("cloudPassword", password)
                        .put("terminalUUID", UUID.randomUUID().toString())))
                .thenApply(result -> getRequiredNodeString(result, "token"));
    }

    private CompletableFuture<Void> setState(String token, int state) {
        logger.debug("[{}] Setting state to {}", name, state);
        HttpUrl url = API_URL.newBuilder()
                             .addQueryParameter("token", token)
                             .addQueryParameter("appName", "Kasa_Android")
                             .addQueryParameter("termID", termId)
                             .addQueryParameter("appVer", "1.4.4.607")
                             .addQueryParameter("ospf", "Android 6.0.1")
                             .addQueryParameter("netType", "wifi")
                             .addQueryParameter("locale", "en_US")
                             .build();
        JsonNode body = object()
                .put("method", "passthrough")
                .set("params", object()
                        .put("deviceId", deviceId)
                        .put("requestData", object()
                                .set("system", object()
                                        .set("set_relay_state", object()
                                                .put("state", state)))
                                .toString()));
        return retryableOperationExecutor.withBackOffAndRetry("set state for plug " + name,
                                                              () -> post(url, body).thenAccept(CloudTpLinkSmartPlug::verifyPlugResponse));
    }

    /// @return the "result" node of the response
    private CompletableFuture<JsonNode> post(HttpUrl url, JsonNode body) {
        Request request = new Request.Builder()
                .url(url)
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        return call(httpClient.newCall(request), RESPONSE_TYPE, 0, LOGGABLE_URL)
                .thenApply(CloudTpLinkSmartPlug::getAcceptedResult);
    }

    private static JsonNode getAcceptedResult(JsonNode response) {
        int errorCode = getRequiredNodeInt(response, "error_code");
        if (errorCode != 0) {
            throw new CloudRejectionException(errorCode, response.path("msg").asText());
        }
        return getRequiredNode(response, "result");
    }

    /// @param result the "result" node of the cloud's response, whose text field `responseData` holds the plug's own response:
    ///               `{"system":{"set_relay_state":{"err_code":0}}}`
    private static void verifyPlugResponse(JsonNode result) {
        JsonNode plugResponse = Json.parse(getRequiredNodeString(result, "responseData"));
        int errorCode = getRequiredNodeInt(getRequiredNode(getRequiredNode(plugResponse, "system"), "set_relay_state"), "err_code");
        if (errorCode != 0) {
            throw new RuntimeException("The plug rejected the command with error code " + errorCode);
        }
    }

    @Retention(RUNTIME)
    @Target({FIELD, PARAMETER, METHOD})
    @BindingAnnotation
    @interface Username {
    }

    @Retention(RUNTIME)
    @Target({FIELD, PARAMETER, METHOD})
    @BindingAnnotation
    @interface Password {
    }

    @Retention(RUNTIME)
    @Target({FIELD, PARAMETER, METHOD})
    @BindingAnnotation
    @interface TermId {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface DeviceId {
    }

    /// A failure of a request that reached the TP-Link cloud and that the cloud rejected.
    private static final class CloudRejectionException extends RuntimeException {
        private CloudRejectionException(int errorCode, String message) {
            super("The TP-Link cloud rejected the request with error code " + errorCode + ": " + checkNotNull(message));
        }
    }
}
