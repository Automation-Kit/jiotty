package net.yudichev.jiotty.connector.tesla.fleet;

import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.net.SslCustomisation;
import net.yudichev.jiotty.common.rest.ContentTypes;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isClientError;
import static net.yudichev.jiotty.common.security.LogRedaction.appendRedacted;

/// Tesla Fleet HTTP plumbing shared between [TeslaFleetImpl] (user/vehicle endpoints) and [TeslaFleetPartnerImpl]
/// (partner endpoints). Both connectors POST the same envelope shape and unwrap the same [ResponseWrapper], so the
/// request building and response unwrapping live here once.
final class TeslaHttp {
    public static final String AUDIENCE = "https://fleet-api.prd.eu.vn.cloud.tesla.com";
    public static final String TOKEN_URL = "https://fleet-auth.prd.vn.cloud.tesla.com/oauth2/v3/token";

    private static final Logger logger = LogManager.getLogger(TeslaHttp.class);

    /// A VIN is 17 characters from an alphabet that excludes I, O and Q, so it cannot collide with a hex token of the same length.
    private static final Pattern VIN = Pattern.compile("\\b[A-HJ-NPR-Z0-9]{17}\\b");
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get(ContentTypes.CONTENT_TYPE_JSON);
    private static final RequestBody EMPTY_JSON_BODY = RequestBody.create(new byte[0], JSON_MEDIA_TYPE);

    private TeslaHttp() {
    }

    /// Creates a customiser that applies `sslCustomisation` to the builder of a Fleet endpoint client.
    ///
    /// @param sslCustomisation the SSL settings of the Fleet endpoint, or empty to leave the builder's SSL settings unchanged
    public static Consumer<OkHttpClient.Builder> createFleetClientCustomiser(Optional<SslCustomisation> sslCustomisation) {
        return builder -> sslCustomisation.ifPresent(customisation -> builder.sslSocketFactory(customisation.socketFactory(), customisation.trustManager()));
    }

    public static String telemetryConfigUrl(String baseUrl, String vin) {
        return baseUrl + "/vehicles/" + vin + "/fleet_telemetry_config";
    }

    /// Creates a builder of a request to `url` that carries `token` as the bearer credential and `routineStatuses` as the request's [RoutineHttpStatuses] tag.
    public static Request.Builder newAuthorisedRequest(String url, String token, RoutineHttpStatuses routineStatuses) {
        return new Request.Builder().url(url).header(AUTHORIZATION, BEARER_PREFIX + token).tag(RoutineHttpStatuses.class, routineStatuses);
    }

    public static <T> Function<ResponseWrapper<T>, T> unwrapOrFail() {
        return responseWrapper -> responseWrapper.responseOrError()
                                                 .map(response -> response,
                                                      error -> {throw new RuntimeException(error);});
    }

    /// Posts `jsonBody` to `url` with `accessToken` as the bearer credential, and parses the response as a Fleet envelope.
    ///
    /// @param <T>             the type of the envelope's response
    /// @param requestId       the id that the request's log lines carry
    /// @param routineStatuses the [RoutineHttpStatuses] that the request carries
    /// @param jsonBody        the request's JSON payload, empty to post an empty body
    public static <T> CompletableFuture<ResponseWrapper<T>> executePost(OkHttpClient httpClient,
                                                                        String requestId,
                                                                        String url,
                                                                        String accessToken,
                                                                        RoutineHttpStatuses routineStatuses,
                                                                        Optional<String> jsonBody,
                                                                        TypeToken<ResponseWrapper<T>> responseType) {
        RequestBody body = jsonBody.map(json -> RequestBody.create(json, JSON_MEDIA_TYPE)).orElse(EMPTY_JSON_BODY);
        Request request = newAuthorisedRequest(url, accessToken, routineStatuses).post(body).build();
        if (logger.isDebugEnabled()) {
            logger.debug("[{}] executing POST {} {}", requestId, withVinsRedacted(url), jsonBody.isPresent() ? withVinsRedacted(jsonBody.get()) : "");
        }
        return callParsingErrorEnvelope(httpClient.newCall(request), responseType).whenComplete(logResult(logger, requestId));
    }

    /// Completes with the parsed envelope of a successful response, and of a client error whose body is a Fleet envelope, because Tesla reports domain
    /// refusals such as an offline vehicle in a 4xx `{"error": …}` envelope. Every VIN in the envelope of a client error is redacted. Every other response
    /// fails the call with the status of the response. Examples are a 401, a 429 and a server error.
    ///
    /// @param <T> the type of the envelope's response
    public static <T> CompletableFuture<ResponseWrapper<T>> callParsingErrorEnvelope(Call theCall, TypeToken<ResponseWrapper<T>> responseType) {
        return RestClients.call(theCall,
                                body -> Json.parse(body, responseType),
                                0,
                                withVinsRedacted(theCall.request().url().toString()),
                                (statusCode, body) -> extractErrorEnvelope(statusCode, body, responseType))
                          .exceptionallyCompose(failure -> HttpResponseException.findIn(failure)
                                                                                .map(HttpResponseException::body)
                                                                                .filter(body -> !body.equals(RestClients.WITHHELD_BODY))
                                                                                .map(envelopeJson -> Json.parse(envelopeJson, responseType))
                                                                                .map(CompletableFuture::completedFuture)
                                                                                .orElseGet(() -> CompletableFuture.failedFuture(failure)));
    }

    /// @param <T> the type of the envelope's response
    /// @return `body` with every VIN redacted, if `statusCode` is a client error with which Tesla reports a refusal and `body` is an envelope that holds a
    ///         response or an error
    private static <T> Optional<String> extractErrorEnvelope(int statusCode, String body, TypeToken<ResponseWrapper<T>> responseType) {
        if (!isClientError(statusCode) || statusCode == UNAUTHORIZED_401 || statusCode == TOO_MANY_REQUESTS_429) {
            return Optional.empty();
        }
        try {
            ResponseWrapper<T> envelope = Json.parse(body, responseType);
            return envelope.response().isPresent() || envelope.error().isPresent() ? Optional.of(withVinsRedacted(body).toString(body.length()))
                                                                                   : Optional.empty();
        } catch (RuntimeException e) {
            // The type alone, because the message of a parse failure can quote the body.
            logger.debug("Unsuccessful response body is not a Fleet envelope: {}", e.getClass());
            return Optional.empty();
        }
    }

    /// Calls with every VIN in the request's URL redacted from the call's log lines and failure messages, which reach logs and operator alerts.
    ///
    /// @param <T> the type of the call's value
    public static <T> CompletableFuture<T> callRedactingVins(Call theCall, TypeToken<? extends T> responseType) {
        return RestClients.call(theCall, responseType, 0, withVinsRedacted(theCall.request().url().toString()));
    }

    /// Logs to `logger` at DEBUG that a `method` request to `url` is starting, with every VIN in `url` redacted.
    ///
    /// @param requestId the id that the request's log lines carry
    public static void logRequest(Logger logger, String requestId, String method, String url) {
        if (logger.isDebugEnabled()) {
            logger.debug("[{}] executing {} {}", requestId, method, withVinsRedacted(url));
        }
    }

    /// Creates a [CompletableFuture#whenComplete] callback that logs the call's outcome to `logger` at DEBUG.
    ///
    /// @param <T>       the type of the call's value
    /// @param requestId the id that the request's log lines carry
    /// @return the callback, whose value argument is `null` when the call failed, and whose failure argument is `null` when the call succeeded
    public static <T> BiConsumer<@Nullable T, @Nullable Throwable> logResult(Logger logger, String requestId) {
        return (result, failure) -> logger.debug("[{}] result {}", requestId, result, failure);
    }

    /// A rendering of `text` with every VIN reduced to its first three characters, deferred to the logging thread. The Tesla fleet API carries the VIN in
    /// request paths and in a `vins` array, and a VIN identifies the vehicle and so its keeper.
    public static StringFormattable withVinsRedacted(String text) {
        return appendable -> {
            var matcher = VIN.matcher(text);
            var appendedTo = 0;
            while (matcher.find()) {
                Append.to(appendable, text, appendedTo, matcher.start());
                appendRedacted(appendable, text, matcher.start(), matcher.end());
                appendedTo = matcher.end();
            }
            Append.to(appendable, text, appendedTo, text.length());
        };
    }
}
