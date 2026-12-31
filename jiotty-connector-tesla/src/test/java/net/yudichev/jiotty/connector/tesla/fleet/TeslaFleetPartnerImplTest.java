package net.yudichev.jiotty.connector.tesla.fleet;

import com.google.common.base.Throwables;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.net.AnyCertificateTrustManager;
import net.yudichev.jiotty.common.net.SslCustomisation;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.OkHttpStubs.PendingCall;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.testutil.LogCapture;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NOT_FOUND_404;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubDeferredCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.takeOnlyPendingCall;
import static net.yudichev.jiotty.connector.tesla.fleet.FleetCallAssertions.assertFailsWithStatus;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaFleetImplTest.FLEET_LOGGER_NAME;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaFleetPartnerImpl.PARTNER_ACCOUNTS_PATH;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaFleetPartnerImpl.PARTNER_PUBLIC_KEY_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@ResourceLock(FLEET_LOGGER_NAME)
class TeslaFleetPartnerImplTest {
    private static final String BASE_URL = "https://fleet.example.com/api/1";
    private static final String CLIENT_ID = "client-id";
    private static final String CLIENT_SECRET = "client-secret";
    private static final String SCOPE = "scope";
    private static final String PARTNER_TOKEN = "partner-token-1";
    private static final String VIN = "5YJ3E1EA1JF000001";
    private static final String DOMAIN = "joulary.example.com";
    private static final SslCustomisation SSL_CUSTOMISATION = AnyCertificateTrustManager.createSslCustomisation();

    @Mock
    private OkHttpClient httpClient;
    private List<PendingCall> pendingCalls;
    private TeslaFleetPartnerImpl partner;

    @BeforeEach
    void setUp() {
        pendingCalls = stubDeferredCalls(httpClient);
        partner = new TeslaFleetPartnerImpl(CLIENT_ID, CLIENT_SECRET, SCOPE, BASE_URL, Optional.empty(), new HttpClientFactoryImpl(Optional.empty())) {
            @Override
            OkHttpClient createHttpClient() {
                return httpClient;
            }

            @Override
            CompletableFuture<String> acquirePartnerToken() {
                return completedFuture(PARTNER_TOKEN);
            }
        };
        partner.start();
    }

    @AfterEach
    void tearDown() {
        if (partner != null) {
            partner.stop();
        }
    }

    @Test
    void registerPartnerDomain_postsTheDomainWithThePartnerTokenAndCompletesWithTheAccount() {
        CompletableFuture<PartnerAccount> result = partner.registerPartnerDomain(DOMAIN);

        PendingCall call = takeOnlyPendingCall(pendingCalls);
        assertThat(call.request().method()).isEqualTo("POST");
        assertThat(call.request().url()).hasToString(BASE_URL + PARTNER_ACCOUNTS_PATH);
        assertThat(call.request().header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + PARTNER_TOKEN);
        assertThat(bodyOf(call.request())).isEqualTo("{\"domain\": \"" + DOMAIN + "\"}");

        call.respond(OK_200, "{\"response\":{\"name\":\"Joulary\",\"domain\":\"" + DOMAIN + "\"}}");
        assertThat(result).succeedsWithin(Duration.ZERO).extracting(PartnerAccount::domain).isEqualTo(DOMAIN);
    }

    @Test
    void registerPartnerDomain_obtainsThePartnerTokenWithTheClientCredentials(@Mock HttpClientFactory httpClientFactory,
                                                                              @Mock OkHttpClient tokenHttpClient,
                                                                              @Captor ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor) {
        String tokenResponseJson = Json.stringify(TokenResponse.builder().setAccessToken(PARTNER_TOKEN).build());
        List<Request> tokenRequests = stubCalls(tokenHttpClient, request -> response(request, OK_200, tokenResponseJson));
        restartWithTheClientsOf(httpClientFactory, customiserCaptor, tokenHttpClient);

        partner.registerPartnerDomain(DOMAIN);

        assertThat(tokenRequests).singleElement().satisfies(tokenRequest -> {
            assertThat(tokenRequest.url()).hasToString(TeslaHttp.TOKEN_URL);
            assertThat(bodyOf(tokenRequest)).contains("grant_type=client_credentials",
                                                      "client_id=" + CLIENT_ID,
                                                      "client_secret=" + CLIENT_SECRET,
                                                      "scope=" + SCOPE);
        });
        assertThat(takeOnlyPendingCall(pendingCalls).request().header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + PARTNER_TOKEN);
    }

    /// An administrator can turn DEBUG on in production, so the token must stay out of the DEBUG lines too.
    @ParameterizedTest
    @ValueSource(strings = {"{\"access_token\":\"" + PARTNER_TOKEN + "\"}", "{\"access_token\":[\"" + PARTNER_TOKEN + "\"]}"})
    void partnerToken_staysOutOfTheLogAndTheFailure(String tokenResponseJson,
                                                    @Mock HttpClientFactory httpClientFactory,
                                                    @Mock OkHttpClient tokenHttpClient,
                                                    @Captor ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor) {
        stubCalls(tokenHttpClient, request -> response(request, OK_200, tokenResponseJson));
        restartWithTheClientsOf(httpClientFactory, customiserCaptor, tokenHttpClient);

        try (var fleetLog = LogCapture.capture(FLEET_LOGGER_NAME, Level.DEBUG);
             var restLog = LogCapture.capture(RestClients.class, Level.DEBUG)) {
            CompletableFuture<PartnerAccount> result = partner.registerPartnerDomain(DOMAIN);
            pendingCalls.forEach(call -> call.fail(new IOException("connection reset")));

            assertThatThrownBy(result::join)
                    .satisfies(failure -> assertThat(Throwables.getStackTraceAsString(failure)).doesNotContain(PARTNER_TOKEN));
            assertThat(fleetLog.lines()).flatExtracting(line -> line.text().toList())
                                        .anyMatch(text -> text.contains("executing POST " + TeslaHttp.TOKEN_URL))
                                        .noneMatch(text -> text.contains(PARTNER_TOKEN));
            assertThat(restLog.lines()).flatExtracting(line -> line.text().toList())
                                       .isNotEmpty()
                                       .noneMatch(text -> text.contains(PARTNER_TOKEN));
        }
    }

    @Test
    void partnerTokenRejected_failsWithTheStatusAndTheOauthErrorCodeAlone(
            @Mock HttpClientFactory httpClientFactory,
            @Mock OkHttpClient tokenHttpClient,
            @Captor ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor) {
        stubCalls(tokenHttpClient,
                  request -> response(request, UNAUTHORIZED_401, "{\"error\":\"invalid_client\",\"error_description\":\"" + CLIENT_ID + " is unknown\"}"));
        restartWithTheClientsOf(httpClientFactory, customiserCaptor, tokenHttpClient);

        CompletableFuture<PartnerAccount> result = partner.registerPartnerDomain(DOMAIN);

        assertThatThrownBy(result::join).rootCause()
                                        .isInstanceOfSatisfying(HttpResponseException.class, e -> {
                                            assertThat(e.statusCode()).isEqualTo(UNAUTHORIZED_401);
                                            assertThat(e.body()).isEqualTo("invalid_client");
                                        });
        assertThat(pendingCalls).isEmpty();
    }

    @Test
    void fleetClient_getsTheSslCustomisation(@Mock HttpClientFactory httpClientFactory,
                                             @Mock OkHttpClient tokenHttpClient,
                                             @Captor ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor) {
        stubDeferredCalls(tokenHttpClient);
        restartWithTheClientsOf(httpClientFactory, customiserCaptor, tokenHttpClient);

        var clientBuilder = new OkHttpClient.Builder();
        customiserCaptor.getValue().accept(clientBuilder);
        assertThat(clientBuilder.build().sslSocketFactory()).isSameAs(SSL_CUSTOMISATION.socketFactory());
    }

    @Test
    void callsAfterStop_returnFuturesThatNeverComplete() {
        partner.stop();

        assertThat(partner.registerPartnerDomain(DOMAIN)).isNotDone();
        assertThat(partner.getPartnerPublicKey(DOMAIN)).isNotDone();
        assertThat(partner.deleteTelemetryConfig(VIN)).isNotDone();
        assertThat(pendingCalls).isEmpty();
    }

    @Test
    void registerPartnerDomain_answeredWithAnErrorEnvelope_failsWithTeslasError() {
        CompletableFuture<PartnerAccount> result = partner.registerPartnerDomain(DOMAIN);

        takeOnlyPendingCall(pendingCalls).respond(BAD_REQUEST_400, "{\"error\":\"domain is not allowed\"}");

        assertThat(result).failsWithin(Duration.ZERO).withThrowableThat().withMessageContaining("domain is not allowed");
    }

    @ParameterizedTest
    @ValueSource(ints = {TOO_MANY_REQUESTS_429, SERVICE_UNAVAILABLE_503})
    void registerPartnerDomain_rateLimitedOrServerError_failsCarryingTheStatus(int status) {
        CompletableFuture<PartnerAccount> result = partner.registerPartnerDomain(DOMAIN);

        takeOnlyPendingCall(pendingCalls).respond(status, "{\"error\":\"try later\"}");

        assertFailsWithStatus(result, status);
    }

    @Test
    void getPartnerPublicKey_getsTheDomainsKeyWithThePartnerToken() {
        CompletableFuture<PartnerPublicKey> result = partner.getPartnerPublicKey(DOMAIN);

        PendingCall call = takeOnlyPendingCall(pendingCalls);
        assertThat(call.request().method()).isEqualTo("GET");
        assertThat(call.request().url()).hasToString(BASE_URL + PARTNER_PUBLIC_KEY_PATH + "?domain=" + DOMAIN);
        assertThat(call.request().header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + PARTNER_TOKEN);

        call.respond(OK_200, "{\"response\":{\"public_key\":\"04abcd\"}}");
        assertThat(result).succeedsWithin(Duration.ZERO).extracting(PartnerPublicKey::publicKey).isEqualTo("04abcd");
    }

    @Test
    void deleteTelemetryConfig_deletesTheVehiclesConfigWithThePartnerToken() {
        CompletableFuture<TelemetryDeleteConfigResponse> result = partner.deleteTelemetryConfig(VIN);

        PendingCall call = takeOnlyPendingCall(pendingCalls);
        assertThat(call.request().method()).isEqualTo("DELETE");
        assertThat(call.request().url()).hasToString(BASE_URL + "/vehicles/" + VIN + "/fleet_telemetry_config");
        assertThat(call.request().header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + PARTNER_TOKEN);

        call.respond(OK_200, "{\"response\":{\"updated_vehicles\":1}}");
        assertThat(result).succeedsWithin(Duration.ZERO).extracting(TelemetryDeleteConfigResponse::updatedVehicles).isEqualTo(1);
    }

    /// The partner token is the application's own, so a rejected token is a failure. A 404 to a deletion reports a vehicle that is not registered with Tesla,
    /// so there is no configuration to delete.
    @ParameterizedTest
    @MethodSource
    void request_carriesItsRoutineStatuses(Function<TeslaFleetPartner, CompletableFuture<?>> partnerCall, RoutineHttpStatuses expectedStatuses) {
        partnerCall.apply(partner);

        assertThat(takeOnlyPendingCall(pendingCalls).request().tag(RoutineHttpStatuses.class)).isEqualTo(expectedStatuses);
    }

    static Stream<Arguments> request_carriesItsRoutineStatuses() {
        return Stream.of(arguments(createNamedCall("register domain", partner -> partner.registerPartnerDomain(DOMAIN)), RoutineHttpStatuses.NONE),
                         arguments(createNamedCall("get public key", partner -> partner.getPartnerPublicKey(DOMAIN)), RoutineHttpStatuses.NONE),
                         arguments(createNamedCall("delete telemetry config", partner -> partner.deleteTelemetryConfig(VIN)),
                                   RoutineHttpStatuses.of(NOT_FOUND_404)));
    }

    @Test
    void stop_shutsDownBothClientsAndCancelsTheirCalls(@Mock HttpClientFactory httpClientFactory,
                                                       @Mock OkHttpClient tokenHttpClient,
                                                       @Mock Dispatcher fleetDispatcher,
                                                       @Mock Dispatcher tokenDispatcher,
                                                       @Captor ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor) {
        stubDeferredCalls(tokenHttpClient);
        restartWithTheClientsOf(httpClientFactory, customiserCaptor, tokenHttpClient);
        // Stopping the first partner shut down the dispatcher of `httpClient`, so this call stubs `httpClient` with a new dispatcher.
        stubDeferredCalls(httpClient);
        ExecutorService fleetExecutor = httpClient.dispatcher().executorService();
        ExecutorService tokenExecutor = tokenHttpClient.dispatcher().executorService();
        when(fleetDispatcher.executorService()).thenReturn(fleetExecutor);
        when(tokenDispatcher.executorService()).thenReturn(tokenExecutor);
        when(httpClient.dispatcher()).thenReturn(fleetDispatcher);
        when(tokenHttpClient.dispatcher()).thenReturn(tokenDispatcher);

        partner.stop();

        assertThat(fleetExecutor.isShutdown()).as("the client of the Fleet endpoint").isTrue();
        verify(fleetDispatcher).cancelAll();
        assertThat(tokenExecutor.isShutdown()).as("the client of the partner-token requests").isTrue();
        verify(tokenDispatcher).cancelAll();
    }

    @Test
    void deleteTelemetryConfig_rejected_failsWithTheStatusAndNoVin() {
        CompletableFuture<TelemetryDeleteConfigResponse> result = partner.deleteTelemetryConfig(VIN);

        takeOnlyPendingCall(pendingCalls).respond(NOT_FOUND_404, "{\"error\":\"vehicle " + VIN + " not found\"}");

        assertThatThrownBy(result::join).rootCause()
                                        .isInstanceOfSatisfying(HttpResponseException.class,
                                                                e -> assertThat(e.statusCode()).isEqualTo(NOT_FOUND_404))
                                        .hasMessageNotContaining(VIN);
    }

    @Test
    void deleteTelemetryConfig_transportFailure_failsWithTheVinRedacted() {
        CompletableFuture<TelemetryDeleteConfigResponse> result = partner.deleteTelemetryConfig(VIN);

        takeOnlyPendingCall(pendingCalls).fail(new IOException("connection reset"));

        assertThatThrownBy(result::join).cause().hasMessageContaining("/vehicles/5YJ").hasMessageNotContaining(VIN);
    }

    /// Stops the partner under test, and starts a new partner that gets the Fleet endpoint's client and `tokenHttpClient` from `httpClientFactory`.
    private void restartWithTheClientsOf(HttpClientFactory httpClientFactory,
                                         ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor,
                                         OkHttpClient tokenHttpClient) {
        when(httpClientFactory.newClient(eq(TeslaFleetPartnerImpl.HTTP_SERVICE), customiserCaptor.capture())).thenReturn(httpClient);
        when(httpClientFactory.newClient(TeslaFleetPartnerImpl.TOKEN_HTTP_SERVICE)).thenReturn(tokenHttpClient);
        partner.stop();
        partner = new TeslaFleetPartnerImpl(CLIENT_ID, CLIENT_SECRET, SCOPE, BASE_URL, Optional.of(SSL_CUSTOMISATION), httpClientFactory);
        partner.start();
    }

    private static Named<Function<TeslaFleetPartner, CompletableFuture<?>>> createNamedCall(String name,
                                                                                            Function<TeslaFleetPartner, CompletableFuture<?>> partnerCall) {
        return named(name, partnerCall);
    }
}
