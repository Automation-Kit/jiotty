package net.yudichev.jiotty.connector.tesla.fleet;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.reflect.TypeToken;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.net.SslCustomisation;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.net.URLEncoder;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NOT_FOUND_404;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdownNow;
import static net.yudichev.jiotty.common.rest.UnsuccessfulResponseDetailExtractor.OAUTH_ERROR_CODE;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.logRequest;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.logResult;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.newAuthorisedRequest;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.withVinsRedacted;

public class TeslaFleetPartnerImpl extends BaseLifecycleComponent implements TeslaFleetPartner {
    @VisibleForTesting
    static final String PARTNER_ACCOUNTS_PATH = "/partner_accounts";
    @VisibleForTesting
    static final String PARTNER_PUBLIC_KEY_PATH = PARTNER_ACCOUNTS_PATH + "/public_key";
    @VisibleForTesting
    static final String HTTP_SERVICE = "tesla_fleet_partner";
    @VisibleForTesting
    static final String TOKEN_HTTP_SERVICE = "tesla_fleet_partner_token";

    private static final Logger logger = LogManager.getLogger(TeslaFleetPartnerImpl.class);

    private static final TypeToken<ResponseWrapper<TelemetryDeleteConfigResponse>> DELETE_CONFIG_RESPONSE_TYPE = new TypeToken<>() {};
    private static final TypeToken<ResponseWrapper<PartnerAccount>> REGISTER_PARTNER_RESPONSE_TYPE = new TypeToken<>() {};
    private static final TypeToken<ResponseWrapper<PartnerPublicKey>> PARTNER_PUBLIC_KEY_RESPONSE_TYPE = new TypeToken<>() {};
    /// The routine statuses of a request to delete a vehicle's telemetry configuration. A 404 reports a vehicle that is not registered with Tesla, so there
    /// is no configuration to delete.
    private static final RoutineHttpStatuses DELETE_CONFIG_ROUTINE_STATUSES = RoutineHttpStatuses.of(NOT_FOUND_404);

    private final String clientId;
    private final String clientSecret;
    private final String scope;
    private final AtomicInteger requestIdGenerator = new AtomicInteger();
    private final String baseUrl;
    private final String registerPartnerDomainUrl;
    private final String partnerPublicKeyUrl;
    private final Consumer<OkHttpClient.Builder> fleetClientCustomiser;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient httpClient;
    /// The client of the partner-token requests. This client must not have the SSL customisation of the Fleet endpoint, because the auth server is a
    /// different endpoint.
    private OkHttpClient tokenHttpClient;

    @Inject
    public TeslaFleetPartnerImpl(@ClientId String clientId,
                                 @ClientSecret String clientSecret,
                                 @Scope String scope,
                                 @BaseUrl String baseUrl,
                                 @Dependency Optional<SslCustomisation> sslCustomisation,
                                 HttpClientFactory httpClientFactory) {
        this.clientId = checkNotNull(clientId);
        this.clientSecret = checkNotNull(clientSecret);
        this.scope = checkNotNull(scope);
        this.baseUrl = checkNotNull(baseUrl);
        fleetClientCustomiser = TeslaHttp.createFleetClientCustomiser(checkNotNull(sslCustomisation));
        this.httpClientFactory = checkNotNull(httpClientFactory);
        registerPartnerDomainUrl = baseUrl + PARTNER_ACCOUNTS_PATH;
        partnerPublicKeyUrl = baseUrl + PARTNER_PUBLIC_KEY_PATH;
    }

    @Override
    protected void doStart() {
        httpClient = createHttpClient();
        tokenHttpClient = httpClientFactory.newClient(TOKEN_HTTP_SERVICE);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdownNow(tokenHttpClient), () -> shutdownNow(httpClient));
    }

    @Override
    public CompletableFuture<PartnerAccount> registerPartnerDomain(String domain) {
        return executeWhileStarted(() -> acquirePartnerToken()
                .thenCompose(partnerToken -> TeslaHttp.executePost(httpClient,
                                                                   nextRequestId(),
                                                                   registerPartnerDomainUrl,
                                                                   partnerToken,
                                                                   RoutineHttpStatuses.NONE,
                                                                   Optional.of("{\"domain\": \"" + domain + "\"}"),
                                                                   REGISTER_PARTNER_RESPONSE_TYPE)
                                                      .thenApply(TeslaHttp.unwrapOrFail())));
    }

    @Override
    public CompletableFuture<PartnerPublicKey> getPartnerPublicKey(String domain) {
        return executeWhileStarted(() -> acquirePartnerToken()
                .thenCompose(partnerToken -> {
                    String url = partnerPublicKeyUrl + "?domain=" + URLEncoder.encode(domain, UTF_8);
                    Request request = newAuthorisedRequest(url, partnerToken, RoutineHttpStatuses.NONE).get().build();
                    String requestId = nextRequestId();
                    logRequest(logger, requestId, "GET", url);
                    return call(httpClient.newCall(request), PARTNER_PUBLIC_KEY_RESPONSE_TYPE, 0)
                            .whenComplete(logResult(logger, requestId))
                            .thenApply(TeslaHttp.unwrapOrFail());
                }));
    }

    @Override
    public CompletableFuture<TelemetryDeleteConfigResponse> deleteTelemetryConfig(String vin) {
        return executeWhileStarted(() -> acquirePartnerToken()
                .thenCompose(partnerToken -> {
                    String url = TeslaHttp.telemetryConfigUrl(baseUrl, vin);
                    Request request = newAuthorisedRequest(url, partnerToken, DELETE_CONFIG_ROUTINE_STATUSES).delete().build();
                    String requestId = nextRequestId();
                    logRequest(logger, requestId, "DELETE", url);
                    return TeslaHttp.callRedactingVins(httpClient.newCall(request), DELETE_CONFIG_RESPONSE_TYPE)
                                    .whenComplete(logResult(logger, requestId))
                                    .thenApply(TeslaHttp.unwrapOrFail());
                }));
    }

    /// Creates the client that sends the requests to the Fleet endpoint. Overridden in tests to inject a deterministic fake.
    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(HTTP_SERVICE, fleetClientCustomiser);
    }

    /// Acquires a partner (client-credentials) token from the Tesla Fleet auth server. Overridden in tests, which have no Tesla auth server to obtain a token
    /// from.
    @VisibleForTesting
    CompletableFuture<String> acquirePartnerToken() {
        RequestBody form = new FormBody.Builder()
                .add("grant_type", "client_credentials")
                .add("client_id", clientId)
                .add("client_secret", clientSecret)
                .add("scope", scope)
                .add("audience", TeslaHttp.AUDIENCE)
                .build();
        Request request = new Request.Builder()
                .url(TeslaHttp.TOKEN_URL)
                .post(form)
                .build();

        String requestId = nextRequestId();
        logRequest(logger, requestId, "POST", TeslaHttp.TOKEN_URL);
        return call(tokenHttpClient.newCall(request),
                    body -> Json.parse(body, TokenResponse.class),
                    0,
                    withVinsRedacted(TeslaHttp.TOKEN_URL),
                    OAUTH_ERROR_CODE)
                .whenComplete(logResult(logger, requestId))
                .thenApply(TokenResponse::accessToken);
    }

    private String nextRequestId() {
        return Integer.toString(requestIdGenerator.incrementAndGet());
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface ClientId {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface ClientSecret {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Scope {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface BaseUrl {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }
}
