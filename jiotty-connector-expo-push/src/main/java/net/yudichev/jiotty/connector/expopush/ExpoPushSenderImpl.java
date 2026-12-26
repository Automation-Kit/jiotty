package net.yudichev.jiotty.connector.expopush;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableMap;
import com.google.common.reflect.TypeToken;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.UnsuccessfulResponseDetailExtractor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.RestClients.DEFAULT_CALL_RETRY_COUNT;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.common.security.LogRedaction.redact;

public class ExpoPushSenderImpl extends BaseLifecycleComponent implements ExpoPushSender {
    /// Maximum number of messages Expo accepts in a single `/push/send` request. Callers must not exceed this; [#send] rejects oversized lists.
    public static final int MAX_MESSAGES_PER_SEND = 100;
    /// Default base URL for Expo's push API; tests override via [BaseUrl].
    public static final String DEFAULT_BASE_URL = "https://exp.host";
    @VisibleForTesting
    static final String HTTP_SERVICE = "expo_push";
    @VisibleForTesting
    static final String SEND_PATH = "/--/api/v2/push/send";
    @VisibleForTesting
    static final String GET_RECEIPTS_PATH = "/--/api/v2/push/getReceipts";
    @VisibleForTesting
    static final Duration RECEIPT_POLL_DELAY = Duration.ofMinutes(20);
    @VisibleForTesting
    static final String DEVICE_NOT_REGISTERED = "DeviceNotRegistered";

    private static final Logger logger = LogManager.getLogger(ExpoPushSenderImpl.class);

    private static final MediaType MEDIA_TYPE_JSON = MediaType.parse("application/json; charset=utf-8");
    private static final ObjectWriter MESSAGES_WRITER = Json.createWriterFor(new TypeToken<List<ExpoPushMessage>>() {});
    private static final ObjectWriter GET_RECEIPTS_REQUEST_WRITER = Json.createWriterFor(GetReceiptsRequest.class);
    /// Extracts Expo's fixed [error code](https://docs.expo.dev/push-notifications/sending-notifications/#request-errors). The other fields of a request
    /// error quote push tokens.
    private static final UnsuccessfulResponseDetailExtractor ERROR_CODE_EXTRACTOR = (_, body) -> Json.tryParse(body, JsonNode.class)
                                                                                                     .map(root -> root.path("errors").path(0).path("code"))
                                                                                                     .filter(JsonNode::isTextual)
                                                                                                     .map(JsonNode::asText);

    private final ExecutorFactory executorFactory;
    private final ExpoPushEventListener eventListener;
    private final Optional<String> accessToken;
    private final String sendUrl;
    private final String getReceiptsUrl;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient httpClient;
    private SchedulingExecutor executor;

    @Inject
    public ExpoPushSenderImpl(ExecutorFactory executorFactory,
                              ExpoPushEventListener eventListener,
                              @AccessToken Optional<String> accessToken,
                              @BaseUrl String baseUrl,
                              HttpClientFactory httpClientFactory) {
        this.executorFactory = checkNotNull(executorFactory);
        this.eventListener = checkNotNull(eventListener);
        this.accessToken = checkNotNull(accessToken);
        checkNotNull(baseUrl);
        sendUrl = baseUrl + SEND_PATH;
        getReceiptsUrl = baseUrl + GET_RECEIPTS_PATH;
        this.httpClientFactory = checkNotNull(httpClientFactory);
    }

    @Override
    protected void doStart() {
        executor = executorFactory.createSingleThreadedSchedulingExecutor("ExpoPush");
        httpClient = httpClientFactory.newClient(HTTP_SERVICE);
    }

    @Override
    protected void doStop() {
        // The shutdown of the client waits for the calls in flight. The executor then handles the responses to send() before the executor closes, and
        // discards a response to a receipts request.
        closeSafelyIfNotNull(logger, () -> shutdown(httpClient), executor);
    }

    @Override
    public CompletableFuture<Void> send(List<ExpoPushMessage> messages) {
        checkArgument(messages.size() <= MAX_MESSAGES_PER_SEND,
                      "too many messages for a single send: %s (max %s)", messages.size(), MAX_MESSAGES_PER_SEND);
        return executeWhileStarted(() -> {
            if (messages.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            return postJson(sendUrl, getAsUnchecked(() -> MESSAGES_WRITER.writeValueAsString(messages)), accessToken)
                    .thenAcceptAsync(response -> handleTicketsResponse(messages, response), executor);
        });
    }

    private void handleTicketsResponse(List<ExpoPushMessage> messages, JsonNode response) {
        JsonNode data = response.get("data");
        if (data == null || !data.isArray() || data.size() != messages.size()) {
            eventListener.onUnexpectedError("Unexpected Expo send response shape for " + messages.size() + " messages: " + describeShape(data));
            return;
        }
        var tokensByTicketIdBuilder = ImmutableMap.<String, String>builderWithExpectedSize(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            JsonNode ticket = data.get(i);
            String token = messages.get(i).token();
            String status = ticket.path("status").asText("");
            if ("ok".equals(status)) {
                String ticketId = ticket.path("id").asText(null);
                if (ticketId != null) {
                    tokensByTicketIdBuilder.put(ticketId, token);
                }
            } else if ("error".equals(status)) {
                handleTokenError(token, ticket, "ticket");
            }
        }
        // buildKeepingLast, so that a ticket id which Expo repeats does not fail the handling of the whole response
        Map<String, String> tokensByTicketId = tokensByTicketIdBuilder.buildKeepingLast();
        if (!tokensByTicketId.isEmpty()) {
            executor.schedule(RECEIPT_POLL_DELAY, () -> pollReceipts(tokensByTicketId));
        }
    }

    private void pollReceipts(Map<String, String> tokensByTicketId) {
        var request = new GetReceiptsRequest(tokensByTicketId.keySet());
        postJson(getReceiptsUrl, getAsUnchecked(() -> GET_RECEIPTS_REQUEST_WRITER.writeValueAsString(request)), accessToken)
                .whenComplete((response, error) -> executor.tryExecute("handleReceipts", () -> ifNotStopped(() -> {
                    if (error == null) {
                        handleReceiptsResponse(tokensByTicketId, response);
                    } else {
                        eventListener.onUnexpectedError("Expo receipts poll failed for " + tokensByTicketId.size() + " tickets: " + error);
                    }
                })));
    }

    private void handleReceiptsResponse(Map<String, String> tokensByTicketId, JsonNode response) {
        JsonNode data = response.get("data");
        if (data == null || !data.isObject()) {
            eventListener.onUnexpectedError("Unexpected Expo receipts response shape: " + describeShape(data));
            return;
        }
        tokensByTicketId.forEach((ticketId, token) -> {
            JsonNode receipt = data.get(ticketId);
            if (receipt == null) {
                return;
            }
            if ("error".equals(receipt.path("status").asText(""))) {
                handleTokenError(token, receipt, "receipt");
            }
        });
    }

    /// Posts `jsonBody` to `url` and parses the response as JSON. The request carries `bearerToken` in its `Authorization` header if the token is present.
    @VisibleForTesting
    CompletableFuture<JsonNode> postJson(String url, String jsonBody, Optional<String> bearerToken) {
        var body = RequestBody.create(jsonBody, MEDIA_TYPE_JSON);
        var requestBuilder = new Request.Builder().url(url).post(body);
        bearerToken.ifPresent(token -> requestBuilder.header(AUTHORIZATION, BEARER_PREFIX + token));
        return call(httpClient.newCall(requestBuilder.build()),
                    Json::parse,
                    DEFAULT_CALL_RETRY_COUNT,
                    appendable -> Append.to(appendable, url),
                    ERROR_CODE_EXTRACTOR);
    }

    /// Describes the type and the size of `data`. The content of `data` can quote push tokens, so the description never includes the content.
    ///
    /// @param data the `data` field of a response, or `null` if the response has no such field
    private static String describeShape(@Nullable JsonNode data) {
        return data == null ? "no data" : "data is " + data.getNodeType() + " with " + data.size() + " elements";
    }

    private void handleTokenError(String token, JsonNode errorNode, String source) {
        String errorType = errorNode.path("details").path("error").asText("");
        if (DEVICE_NOT_REGISTERED.equals(errorType)) {
            eventListener.onDeadToken(token);
        } else {
            // Expo's `message` field quotes the push token, so the description carries the error type alone.
            eventListener.onUnexpectedError("Expo push " + source + " error for token " + redact(token) + ": " + errorType);
        }
    }

    /// The body of a request to {@value #GET_RECEIPTS_PATH}.
    private record GetReceiptsRequest(Set<String> ids) {
        private GetReceiptsRequest {
            checkNotNull(ids);
        }
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface AccessToken {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface BaseUrl {
    }
}
