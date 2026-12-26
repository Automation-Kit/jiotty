package net.yudichev.jiotty.connector.tesla.fleet;

import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.reflect.TypeToken;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.net.SslCustomisation;
import net.yudichev.jiotty.common.observer.ObservableValue;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.connector.tesla.fleet.TeslaVehicle.CommandResult;
import net.yudichev.jiotty.security.OAuth2TokenManager;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.net.URLEncoder;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.CompletableFutures.failure;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.net.RejectedCredential.indicatesRejectedCredential;
import static net.yudichev.jiotty.common.rest.HttpStatuses.REQUEST_TIMEOUT_408;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.logRequest;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.logResult;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.newAuthorisedRequest;

public class TeslaFleetImpl extends BaseLifecycleComponent implements TeslaFleet {
    public static final AuthState.Success SUCCESS = new AuthState.Success("SUCCESS");

    /// What the token state reads as until the token manager delivers the first real one, which it does on its own executor.
    @VisibleForTesting
    static final AuthState INITIAL_STATE = new AuthState.TransientFailure("Not authenticated yet");
    @VisibleForTesting
    static final String HTTP_SERVICE = "tesla_fleet";

    private static final Logger logger = LogManager.getLogger(TeslaFleetImpl.class);

    private static final TypeToken<ResponseWrapper<List<TeslaVehicleData>>> LIST_VEHICLES_RESPONSE_TYPE = new TypeToken<>() {};
    private static final TypeToken<ResponseWrapper<CommandResponse>> CMD_RESPONSE_TYPE = new TypeToken<>() {};
    private static final TypeToken<ResponseWrapper<TelemetryCreateConfigResponse>> CREATE_CONFIG_RESPONSE_TYPE = new TypeToken<>() {};
    private static final ObjectWriter CREATE_CONFIG_REQUEST_WRITER = Json.createWriterFor(TelemetryCreateConfigRequest.class);
    private static final ObjectWriter FLEET_STATUS_REQUEST_WRITER = Json.createWriterFor(TelemetryFleetStatusRequest.class);
    /// The routine statuses of a request that Tesla's servers process without the car. A 401 rejects one user's token.
    private static final RoutineHttpStatuses SERVER_ROUTINE_STATUSES = RoutineHttpStatuses.of(UNAUTHORIZED_401);
    /// The routine statuses of a request that Tesla's servers pass to the car. A 401 rejects one user's token, and a 408 reports a car that is asleep or
    /// offline.
    private static final RoutineHttpStatuses CAR_ROUTINE_STATUSES = RoutineHttpStatuses.of(UNAUTHORIZED_401, REQUEST_TIMEOUT_408);
    private final OAuth2TokenManager tokenManager;
    private final String baseUrl;
    private final String logSubjectId;
    private final AtomicInteger requestIdGenerator = new AtomicInteger();
    private final String listVehiclesUrl;
    private final String telemetryConfigCreateUrl;
    private final Consumer<OkHttpClient.Builder> fleetClientCustomiser;
    private final ObservableValue<AuthState> accessTokenObservable;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient httpClient;
    private @Nullable Closeable tokenSubscription;

    @Inject
    public TeslaFleetImpl(@Dependency OAuth2TokenManager tokenManager,
                          @BaseUrl String baseUrl,
                          @LogSubjectId String logSubjectId,
                          @Dependency Optional<SslCustomisation> sslCustomisation,
                          TaskFailureReporter taskFailureReporter,
                          HttpClientFactory httpClientFactory) {
        checkNotNull(taskFailureReporter);
        accessTokenObservable = ObservableValue.concurrent(INITIAL_STATE, e -> taskFailureReporter.onTaskException("Delivering the Tesla access token", e));
        this.tokenManager = checkNotNull(tokenManager);
        this.baseUrl = checkNotNull(baseUrl);
        this.logSubjectId = checkNotNull(logSubjectId);
        fleetClientCustomiser = TeslaHttp.createFleetClientCustomiser(checkNotNull(sslCustomisation));
        this.httpClientFactory = checkNotNull(httpClientFactory);
        listVehiclesUrl = baseUrl + "/vehicles";
        telemetryConfigCreateUrl = listVehiclesUrl + "/fleet_telemetry_config";
    }

    @Override
    protected void doStart() {
        httpClient = createHttpClient();
        tokenSubscription = tokenManager.subscribeToAccessTokenState(accessTokenObservable);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, tokenSubscription, () -> shutdown(httpClient));
    }

    /// Creates the client that sends every Fleet request. Overridden in tests to inject a deterministic fake.
    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(HTTP_SERVICE, fleetClientCustomiser);
    }

    @Override
    public Closeable subscribeToTokenState(Consumer<AuthState> handler) {
        return whenStartedAndNotLifecycling(() -> accessTokenObservable.subscribe(authState -> handler.accept(switch (authState) {
            case AuthState.Failure failure -> failure;
            case AuthState.Success _ -> SUCCESS; // hide the actual token
        })));
    }

    @Override
    public void onNewAuthCode(String authCode, String redirectUri, Optional<String> codeVerifier) {
        whenStartedAndNotLifecycling(() -> tokenManager.onNewAuthCode(authCode, redirectUri, codeVerifier));
    }

    @Override
    public CompletableFuture<List<TeslaVehicleData>> listVehicles() {
        return withValidTokenOrFail(accessToken -> {
            Request request = newAuthorisedRequest(listVehiclesUrl, accessToken, SERVER_ROUTINE_STATUSES).get().build();

            String requestId = nextRequestId();
            logRequest(logger, requestId, "GET", listVehiclesUrl);
            // https://developer.tesla.com/docs/fleet-api/endpoints/vehicle-endpoints#list
            // Ignoring pagination
            return call(httpClient.newCall(request), LIST_VEHICLES_RESPONSE_TYPE, 0)
                    .whenComplete(logResult(logger, requestId))
                    .thenApply(listResponseWrapper -> listResponseWrapper.response()
                                                                         .orElseThrow(() -> new RuntimeException("No 'response' attribute in response")));
        });
    }

    @Override
    public CompletableFuture<TelemetryCreateConfigResponse> telemetryCreateConfig(TelemetryCreateConfigRequest request) {
        return executePost(telemetryConfigCreateUrl,
                           SERVER_ROUTINE_STATUSES,
                           getAsUnchecked(() -> CREATE_CONFIG_REQUEST_WRITER.writeValueAsString(request)),
                           CREATE_CONFIG_RESPONSE_TYPE)
                .thenApply(TeslaHttp.unwrapOrFail());
    }

    @Override
    public TeslaVehicle vehicle(String vin) {
        return new TeslaVehicleImpl(vin);
    }

    /// Runs `code` with the current access token, and invalidates that token if the API rejects it. The invalidation is attached to the future that `code`
    /// returns, which a cancellation of the returned future does not reach. A rejection that arrives after a retrying caller has cancelled the returned
    /// future therefore invalidates the token.
    ///
    /// @param <T> the type of the call's value
    private <T> CompletableFuture<T> withValidTokenOrFail(Function<String, CompletableFuture<T>> code) {
        return executeWhileStarted(() -> switch (accessTokenObservable.get()) {
            case AuthState.Success success -> {
                String accessToken = success.authInfo();
                CompletableFuture<T> callFuture = code.apply(accessToken);
                callFuture.whenComplete((_, throwable) -> {
                    if (throwable != null && indicatesRejectedCredential(throwable)) {
                        try {
                            // A response arriving during teardown finds this component stopped, and invalidate() would then throw.
                            ifNotStopped(() -> tokenManager.invalidate(accessToken, "Tesla Fleet API rejected the credential"));
                        } catch (RuntimeException e) {
                            // The future that `whenComplete` returns is discarded, so the exception is logged here.
                            logger.info("[{}] Failed to invalidate the rejected credential", logSubjectId, e);
                        }
                    }
                });
                yield callFuture;
            }
            case AuthState.Failure failure -> failure(failure.description());
        });
    }

    private <T> CompletableFuture<Optional<T>> executeGetForData(String url, TypeToken<ResponseWrapper<T>> responseType) {
        return withValidTokenOrFail(accessToken -> {
            Request request = newAuthorisedRequest(url, accessToken, CAR_ROUTINE_STATUSES).get().build();
            String requestId = nextRequestId();
            logRequest(logger, requestId, "GET", url);
            return TeslaHttp.callRedactingVins(httpClient.newCall(request), responseType)
                            .whenComplete(logResult(logger, requestId))
                            .thenApply(responseWrapper -> Optional.of(TeslaHttp.<T>unwrapOrFail().apply(responseWrapper)))
                            .exceptionallyCompose(failure -> isCarOffline(failure) ? CompletableFuture.completedFuture(Optional.empty())
                                                                                   : CompletableFuture.failedFuture(failure));
        });
    }

    private static boolean isCarOffline(Throwable failure) {
        return HttpResponseException.findIn(failure).filter(httpFailure -> httpFailure.statusCode() == REQUEST_TIMEOUT_408).isPresent();
    }

    private <T> CompletableFuture<T> executeGet(String url, TypeToken<ResponseWrapper<T>> responseType) {
        return withValidTokenOrFail(accessToken -> {
            Request request = newAuthorisedRequest(url, accessToken, SERVER_ROUTINE_STATUSES).get().build();
            return TeslaHttp.callRedactingVins(httpClient.newCall(request), responseType).thenApply(TeslaHttp.unwrapOrFail());
        });
    }

    /// @param jsonBody the command's JSON payload, or `null` to post an empty body
    private CompletableFuture<CommandResult> postCommand(String url, @Nullable String jsonBody) {
        return executePost(url, CAR_ROUTINE_STATUSES, jsonBody, CMD_RESPONSE_TYPE)
                .thenApply(responseWrapper ->
                                   responseWrapper.responseOrError().map(
                                           response -> response.result() ? CommandResult.accepted()
                                                                         : new CommandResult.Refused(response.reason().orElse("unknown reason")),
                                           CommandResult.Unavailable::new));
    }

    /// @param <T>             the type of the envelope's response
    /// @param routineStatuses the [RoutineHttpStatuses] that the request carries
    /// @param jsonBody        the request's JSON payload, or `null` to post an empty body
    private <T> CompletableFuture<ResponseWrapper<T>> executePost(String url,
                                                                  RoutineHttpStatuses routineStatuses,
                                                                  @Nullable String jsonBody,
                                                                  TypeToken<ResponseWrapper<T>> responseType) {
        return withValidTokenOrFail(accessToken -> TeslaHttp.executePost(httpClient,
                                                                         nextRequestId(),
                                                                         url,
                                                                         accessToken,
                                                                         routineStatuses,
                                                                         Optional.ofNullable(jsonBody),
                                                                         responseType));
    }

    private <T> CompletableFuture<T> executeDelete(String url, TypeToken<ResponseWrapper<T>> responseType) {
        return withValidTokenOrFail(accessToken -> {
            Request request = newAuthorisedRequest(url, accessToken, SERVER_ROUTINE_STATUSES).delete().build();
            String requestId = nextRequestId();
            logRequest(logger, requestId, "DELETE", url);
            return TeslaHttp.callParsingErrorEnvelope(httpClient.newCall(request), responseType)
                            .whenComplete(logResult(logger, requestId))
                            .thenApply(TeslaHttp.unwrapOrFail());
        });
    }

    /// @return an id that starts with the log subject id, if the log subject id is not empty
    private String nextRequestId() {
        int requestNumber = requestIdGenerator.incrementAndGet();
        return logSubjectId.isEmpty() ? Integer.toString(requestNumber) : logSubjectId + ' ' + requestNumber;
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface BaseUrl {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface LogSubjectId {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }

    private final class TeslaVehicleImpl implements TeslaVehicle {
        private static final TypeToken<ResponseWrapper<VehicleData>> GET_VEHICLE_DATA_RESPONSE_TYPE = new TypeToken<>() {};
        private static final TypeToken<ResponseWrapper<WakeUpResult>> WAKE_UP_RESPONSE_TYPE = new TypeToken<>() {};
        private static final TypeToken<ResponseWrapper<TelemetryGetConfigResponse>> GET_CONFIG_RESPONSE_TYPE = new TypeToken<>() {};
        private static final TypeToken<ResponseWrapper<TelemetryDeleteConfigResponse>> DELETE_CONFIG_RESPONSE_TYPE = new TypeToken<>() {};
        private static final TypeToken<ResponseWrapper<TelemetryFleetStatus>> FLEET_STATUS_RESPONSE_TYPE = new TypeToken<>() {};
        private static final TypeToken<ResponseWrapper<TelemetryFleetErrorsResponse>> FLEET_ERRORS_RESPONSE_TYPE = new TypeToken<>() {};

        private final String vin;
        private final String getDataUrl;
        private final String telemetryConfigUrl;
        private final String telemetryFleetErrorsUrl;
        private final String telemetryFleetStatusUrl;
        private final String wakeUpUrl;
        private final String setChargeLimitUrl;
        private final String chargeStartUrl;
        private final String chargeStopUrl;
        private final String autoConditioningStartUrl;
        private final String autoConditioningStopUrl;

        TeslaVehicleImpl(String vin) {
            this.vin = checkNotNull(vin);
            getDataUrl = baseUrl + "/vehicles/" + vin + "/vehicle_data";
            telemetryConfigUrl = TeslaHttp.telemetryConfigUrl(baseUrl, vin);
            telemetryFleetErrorsUrl = baseUrl + "/vehicles/" + vin + "/fleet_telemetry_errors";
            telemetryFleetStatusUrl = baseUrl + "/vehicles/fleet_status";
            wakeUpUrl = baseUrl + "/vehicles/" + vin + "/wake_up";
            setChargeLimitUrl = baseUrl + "/vehicles/" + vin + "/command/set_charge_limit";
            chargeStartUrl = baseUrl + "/vehicles/" + vin + "/command/charge_start";
            chargeStopUrl = baseUrl + "/vehicles/" + vin + "/command/charge_stop";
            autoConditioningStartUrl = baseUrl + "/vehicles/" + vin + "/command/auto_conditioning_start";
            autoConditioningStopUrl = baseUrl + "/vehicles/" + vin + "/command/auto_conditioning_stop";
        }

        @Override
        public CompletableFuture<Optional<VehicleData>> getData(Set<Endpoint> endpoints) {
            /*
            String of URL-encoded, semicolon-separated values. Can be many of 'charge_state', 'climate_state', 'closures_state', 'drive_state',
             'gui_settings', 'location_data', 'charge_schedule_data', 'preconditioning_schedule_data', 'vehicle_config', 'vehicle_state',
              'vehicle_data_combo'. The 'location_data' and 'location_state' endpoints require 'vehicle_location' scope
             */
            // GET vehicle_data
            var endpointIds = new StringJoiner(";");
            for (Endpoint endpoint : endpoints) {
                endpointIds.add(endpoint.id());
            }
            String url = getDataUrl + "?endpoints=" + URLEncoder.encode(endpointIds.toString(), UTF_8);
            return executeGetForData(url, GET_VEHICLE_DATA_RESPONSE_TYPE);
        }

        @Override
        public String vin() {
            return vin;
        }

        @Override
        public CompletableFuture<Void> wakeUp() {
            return executePost(wakeUpUrl, CAR_ROUTINE_STATUSES, null, WAKE_UP_RESPONSE_TYPE)
                    .thenApply(TeslaHttp.unwrapOrFail())
                    .thenApply(_ -> null);
        }

        @Override
        public CompletableFuture<CommandResult> setChargeLimit(int limitPercent) {
            String json = "{\"percent\":" + limitPercent + "}";
            return postCommand(setChargeLimitUrl, json);
        }

        @Override
        public CompletableFuture<CommandResult> startCharge() {
            return postCommand(chargeStartUrl, null);
        }

        @Override
        public CompletableFuture<CommandResult> stopCharge() {
            return postCommand(chargeStopUrl, null);
        }

        @Override
        public CompletableFuture<CommandResult> startAutoConditioning() {
            return postCommand(autoConditioningStartUrl, null);
        }

        @Override
        public CompletableFuture<CommandResult> stopAutoConditioning() {
            return postCommand(autoConditioningStopUrl, null);
        }

        @Override
        public CompletableFuture<TelemetryGetConfigResponse> telemetryGetConfig() {
            return executeGet(telemetryConfigUrl, GET_CONFIG_RESPONSE_TYPE);
        }

        @Override
        public CompletableFuture<TelemetryDeleteConfigResponse> telemetryDeleteConfig() {
            return executeDelete(telemetryConfigUrl, DELETE_CONFIG_RESPONSE_TYPE);
        }

        @Override
        public CompletableFuture<TelemetryFleetStatus> telemetryFleetStatus() {
            return executePost(telemetryFleetStatusUrl,
                               SERVER_ROUTINE_STATUSES,
                               getAsUnchecked(() -> FLEET_STATUS_REQUEST_WRITER.writeValueAsString(TelemetryFleetStatusRequest.of(ImmutableList.of(vin)))),
                               FLEET_STATUS_RESPONSE_TYPE)
                    .thenApply(TeslaHttp.unwrapOrFail());
        }

        @Override
        public CompletableFuture<TelemetryFleetErrorsResponse> telemetryFleetErrors() {
            return executeGet(telemetryFleetErrorsUrl, FLEET_ERRORS_RESPONSE_TYPE);
        }
    }
}