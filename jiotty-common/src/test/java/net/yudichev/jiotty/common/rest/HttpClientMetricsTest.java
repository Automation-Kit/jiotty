package net.yudichev.jiotty.common.rest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.rest.HttpClientMetrics.CallOutcome;
import okhttp3.Authenticator;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static com.google.common.net.HttpHeaders.LOCATION;
import static com.google.common.net.HttpHeaders.WWW_AUTHENTICATE;
import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.metrics.PrometheusRegistries.createPrometheusRegistry;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_GATEWAY_502;
import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.MOVED_PERMANENTLY_301;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NOT_FOUND_404;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NO_CONTENT_204;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.createResponseWithUnreadableBody;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class HttpClientMetricsTest {
    private static final String SERVICE = "test_service";
    private static final Duration COMPLETION_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration SHORT_CLIENT_TIMEOUT = Duration.ofMillis(300);
    private static final HttpUrl API_URL = HttpUrl.get("https://api.example/");
    private static final Request TAGGED_REQUEST = new Request.Builder().url(API_URL)
                                                                       .tag(HttpRequestMetricTags.class, HttpRequestMetricTags.of(Kind.PRIMARY))
                                                                       .tag(RoutineHttpStatuses.class, RoutineHttpStatuses.of(UNAUTHORIZED_401))
                                                                       .build();
    private static final Request UNTAGGED_REQUEST = new Request.Builder().url(API_URL).build();

    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    private final HttpClientFactory factory = new HttpClientFactoryImpl(Optional.of(meterRegistry));
    /// Holds the body of every response of [#respondWithAnEndlessBody] open until the test ends.
    private final CountDownLatch testEnd = new CountDownLatch(1);
    /// The client of the test, shut down after it; `null` in a test that builds none.
    private @Nullable OkHttpClient client;
    /// The server of the test, closed after it; `null` in a test that starts none.
    private @Nullable LoopbackHttpServer server;

    @AfterEach
    void tearDown() {
        testEnd.countDown();
        if (client != null) {
            RestClients.shutdownNow(client);
        }
        closeIfNotNull(server);
    }

    @ParameterizedTest
    @MethodSource
    void call_completed_recordsTheStatusAndTheOutcomeOfTheResponse(int code, String status, CallOutcome outcome) throws IOException {
        execute(createClientRespondingWith(code), TAGGED_REQUEST);

        assertOnlySample(status);
        assertOnlyCount(outcome);
    }

    static Stream<Arguments> call_completed_recordsTheStatusAndTheOutcomeOfTheResponse() {
        return Stream.of(arguments(OK_200, "200", CallOutcome.SUCCESS),
                         arguments(NO_CONTENT_204, "204", CallOutcome.SUCCESS),
                         // A routine status of the request.
                         arguments(UNAUTHORIZED_401, "401", CallOutcome.ROUTINE),
                         arguments(FORBIDDEN_403, "403", CallOutcome.FAILURE),
                         arguments(NOT_FOUND_404, "404", CallOutcome.FAILURE),
                         arguments(BAD_GATEWAY_502, "502", CallOutcome.FAILURE),
                         // The first and the last valid code, and the invalid code next to each.
                         arguments(100, "100", CallOutcome.FAILURE),
                         arguments(599, "599", CallOutcome.FAILURE),
                         arguments(99, HttpClientMetrics.OTHER_STATUS, CallOutcome.FAILURE),
                         arguments(600, HttpClientMetrics.OTHER_STATUS, CallOutcome.FAILURE));
    }

    @Test
    void call_ofARequestWithoutRoutineStatuses_countsAnyNon2xxResponseAsAFailure() throws IOException {
        execute(createClientRespondingWith(UNAUTHORIZED_401), UNTAGGED_REQUEST);

        assertOnlyCount(CallOutcome.FAILURE);
    }

    @ParameterizedTest
    @EnumSource(CallOutcome.class)
    void callCounters_existAtZeroBeforeTheFirstCall(CallOutcome outcome) {
        createClientRespondingWith(OK_200);

        assertThat(callCount(outcome)).isZero();
    }

    @Test
    void requestTimer_publishesHistogramBuckets() throws IOException {
        MeterRegistry prometheusRegistry = createPrometheusRegistry();
        client = new HttpClientFactoryImpl(Optional.of(prometheusRegistry))
                .newClient(SERVICE, builder -> builder.addInterceptor(chain -> response(chain.request(), OK_200, "")));

        execute(client, UNTAGGED_REQUEST);

        assertThat(prometheusRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timer().takeSnapshot().histogramCounts()).isNotEmpty();
    }

    @Test
    void callCounters_carryTheServiceAndTheOutcomeOnly() {
        createClientRespondingWith(OK_200);

        assertThat(meterRegistry.get(HttpClientFactory.CALL_COUNTER_NAME).counters())
                .hasSize(CallOutcome.values().length)
                .allSatisfy(counter -> assertThat(counter.getId().getTags())
                        .extracting(Tag::getKey)
                        .containsExactlyInAnyOrder(HttpClientFactory.SERVICE_TAG, HttpClientFactory.OUTCOME_TAG));
    }

    @Test
    void callCounters_ofTwoClientsOfOneService_areShared() throws IOException {
        execute(createClientRespondingWith(OK_200), UNTAGGED_REQUEST);
        execute(createClientRespondingWith(OK_200), UNTAGGED_REQUEST);

        assertThat(callCount(CallOutcome.SUCCESS)).isEqualTo(2);
    }

    @Test
    void call_failedBeforeSendingARequest_isTimedFromTheStartOfTheCall() {
        OkHttpClient newClient = createClient(builder -> builder.dns(host -> {
            clock.add(Duration.ofSeconds(1));
            throw new UnknownHostException(host);
        }));

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isInstanceOf(UnknownHostException.class);

        assertThat(assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS).totalTime(SECONDS)).isEqualTo(1.0);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    @Test
    void call_isTimedFromSendingTheFirstRequestUntilTheBodyEnds() throws IOException {
        HttpUrl url = startServer().addStatusHandler("/", OK_200).url("/").newBuilder().host("api.example").build();
        Dns slowDns = _ -> {
            clock.add(Duration.ofSeconds(5));
            return List.of(InetAddress.getLoopbackAddress());
        };
        OkHttpClient newClient = createClient(builder -> builder.dns(slowDns).addNetworkInterceptor(createInterceptorAdvancingClockBy(Duration.ofSeconds(2))));

        try (Response response = newClient.newCall(new Request.Builder().url(url).build()).execute()) {
            clock.add(Duration.ofSeconds(1));
            assertThat(response.body().bytes()).isEmpty();
            // The caller closes the response 10 seconds after reading the body. The timer must not count those seconds.
            clock.add(Duration.ofSeconds(10));
        }

        assertThat(assertOnlySample(OK_200).totalTime(SECONDS)).isEqualTo(3.0);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    @Test
    void call_redirected_isOneSampleOfTheFinalResponseAndOfTheTimeOfBothRequests() throws IOException {
        LoopbackHttpServer startedServer = startServer().addHandler("/moved", redirectTo("/target")).addStatusHandler("/target", OK_200);
        OkHttpClient newClient = createClient(builder -> builder.followRedirects(true)
                                                                .addNetworkInterceptor(createInterceptorAdvancingClockBy(Duration.ofSeconds(2))));

        execute(newClient, new Request.Builder().url(startedServer.url("/moved")).build());

        assertThat(assertOnlySample(OK_200).totalTime(SECONDS)).isEqualTo(4.0);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    /// The [Authenticator] responds to the challenge with a new request that does not copy the tags of the challenged request.
    @Test
    void call_challengeToWhichAnAuthenticatorResponds_isOneSampleOfTheFinalResponseAndOfTheTimeOfBothRequests() throws IOException {
        LoopbackHttpServer startedServer = startServer().addHandler("/", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey(AUTHORIZATION)) {
                    exchange.sendResponseHeaders(OK_200, -1);
                } else {
                    exchange.getResponseHeaders().add(WWW_AUTHENTICATE, "Bearer");
                    exchange.sendResponseHeaders(UNAUTHORIZED_401, -1);
                }
            }
        });
        Authenticator authenticator = (_, response) -> new Request.Builder().url(response.request().url()).header(AUTHORIZATION, "token").build();
        OkHttpClient newClient = createClient(builder -> builder.authenticator(authenticator)
                                                                .addNetworkInterceptor(createInterceptorAdvancingClockBy(Duration.ofSeconds(2))));

        execute(newClient, new Request.Builder().url(startedServer.url("/")).build());

        assertThat(assertOnlySample(OK_200).totalTime(SECONDS)).isEqualTo(4.0);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    @Test
    void call_retriedByAnInterceptor_isOneSampleOfTheFinalResponse() throws IOException {
        OkHttpClient newClient = createClient(builder -> builder.addInterceptor(chain -> {
            closeIfNotNull(chain.proceed(chain.request()));
            return chain.proceed(chain.request().newBuilder().header("Retry", "1").build());
        }).addInterceptor(chain -> response(chain.request(), chain.request().header("Retry") == null ? BAD_GATEWAY_502 : OK_200, "{}")));

        execute(newClient, TAGGED_REQUEST);

        assertOnlySample(OK_200);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    @Test
    void call_responseHasTheBodyThatTheServiceSent() throws IOException {
        try (Response response = createClientRespondingWith(OK_200).newCall(TAGGED_REQUEST).execute()) {
            assertThat(response.body().contentLength()).isEqualTo(2);
            assertThat(response.body().contentType()).hasToString("application/json; charset=utf-8");
            assertThat(response.body().string()).isEqualTo("{}");
        }
    }

    @Test
    void call_bodyClosedUnread_recordsTheStatusOfTheResponse() throws IOException {
        closeIfNotNull(createClientRespondingWith(OK_200).newCall(TAGGED_REQUEST).execute());

        assertOnlySample(OK_200);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    @Test
    void call_bodyFailsToBeRead_isRecordedOnceAsAnIoError() {
        OkHttpClient newClient = createClient(builder -> builder.addInterceptor(
                chain -> createResponseWithUnreadableBody(chain.request(), OK_200, new IOException("connection reset"))));

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isInstanceOf(IOException.class).hasMessage("connection reset");

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    /// Runs the client against a socket that accepts the connection and never responds.
    @Test
    void call_timedOutBeforeAResponse_isRecordedAsAnIoError() throws IOException {
        try (ServerSocket silentServer = createSilentServer()) {
            OkHttpClient newClient = factory.newClient(SERVICE, SHORT_CLIENT_TIMEOUT);
            client = newClient;

            assertThatThrownBy(() -> execute(newClient, createRequestTo(silentServer))).isInstanceOf(IOException.class);
        }

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    @Test
    void call_timedOutInTheMiddleOfTheBody_isRecordedAsAnIoError() {
        LoopbackHttpServer startedServer = startServer().addHandler("/", this::respondWithAnEndlessBody);
        OkHttpClient newClient = factory.newClient(SERVICE, SHORT_CLIENT_TIMEOUT);
        client = newClient;

        assertThatThrownBy(() -> execute(newClient, new Request.Builder().url(startedServer.url("/")).build())).isInstanceOf(IOException.class);

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    @Test
    void call_cancelledOnAClientInUse_isRecordedAsAnIoError() {
        OkHttpClient newClient = createClient(builder -> builder.addInterceptor(chain -> {
            chain.call().cancel();
            throw new IOException("Canceled");
        }));

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isInstanceOf(IOException.class).hasMessage("Canceled");

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    /// OkHttp closes the body of the response, and then fails the call.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_cancelledOnceTheResponseHasArrived_isRecordedAsAnIoError(boolean streaming) {
        OkHttpClient newClient = createClientCancellingEachCall(streaming, Call::cancel);

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isInstanceOf(IOException.class).hasMessage("Canceled");

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void call_cancelledByTheShutdownOfTheClientOnceTheResponseHasArrived_isNotRecorded(boolean streaming) {
        OkHttpClient newClient = createClientCancellingEachCall(streaming, _ -> RestClients.shutdownNow(checkNotNull(client)));

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isInstanceOf(IOException.class).hasMessage("Canceled");

        assertNothingRecorded();
    }

    @Test
    void call_cancelledBeforeTheBodyIsClosedUnread_isRecordedAsAnIoError() throws IOException {
        Call call = createClientRespondingWith(OK_200).newCall(TAGGED_REQUEST);
        Response response = call.execute();
        call.cancel();

        closeIfNotNull(response);

        assertOnlySample(HttpClientMetrics.IO_ERROR_STATUS);
        assertOnlyCount(CallOutcome.FAILURE);
    }

    @Test
    void call_cancelledOnceTheBodyHasBeenRead_recordsTheStatusOfTheResponse() throws IOException {
        Call call = createClientRespondingWith(OK_200).newCall(TAGGED_REQUEST);

        try (Response response = call.execute()) {
            assertThat(response.body().string()).isEqualTo("{}");
            call.cancel();
        }

        assertOnlySample(OK_200);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    /// The client has more calls than it runs at once, so some of the calls are still queued when the client is shut down.
    @Test
    void calls_failedByTheShutdownOfTheClient_areNotRecorded() throws IOException {
        List<CompletableFuture<byte[]>> bodies = new ArrayList<>();
        try (ServerSocket silentServer = createSilentServer()) {
            OkHttpClient newClient = createClient(_ -> {});
            Request request = createRequestTo(silentServer);
            int callCount = newClient.dispatcher().getMaxRequestsPerHost() + 3;
            for (int i = 0; i < callCount; i++) {
                bodies.add(enqueue(newClient.newCall(request), () -> {}));
            }

            RestClients.shutdownNow(newClient);

            assertThat(bodies).allSatisfy(HttpClientMetricsTest::assertFailsWithAnIoException);
        }
        assertNothingRecorded();
    }

    @Test
    void call_failedInTheMiddleOfTheBodyByTheShutdownOfTheClient_isNotRecorded() {
        LoopbackHttpServer startedServer = startServer().addHandler("/", this::respondWithAnEndlessBody);
        OkHttpClient newClient = createClient(_ -> {});

        CompletableFuture<byte[]> body = enqueue(newClient.newCall(new Request.Builder().url(startedServer.url("/")).build()),
                                                 () -> RestClients.shutdownNow(newClient));

        assertFailsWithAnIoException(body);
        assertNothingRecorded();
    }

    @Test
    void call_failedByAnExceptionThatIsNoIoException_throwsItAndIsNotRecorded() {
        var bug = new IllegalStateException("bug");
        OkHttpClient newClient = createClient(builder -> builder.dns(_ -> {
            throw bug;
        }));

        assertThatThrownBy(() -> execute(newClient, TAGGED_REQUEST)).isSameAs(bug);

        assertNothingRecorded();
    }

    @Test
    void streamingCall_isRecordedOnceTheFinalResponseHeadersHaveArrived() {
        LoopbackHttpServer startedServer = startServer().addHandler("/moved", redirectTo("/events"))
                                                        .addHandler("/events", this::respondWithAnEndlessBody);
        Interceptor interceptor = createInterceptorAdvancingClockBy(Duration.ofSeconds(2));
        OkHttpClient newClient = factory.newStreamingClient(SERVICE, builder -> builder.followRedirects(true).addNetworkInterceptor(interceptor));
        client = newClient;

        CompletableFuture<byte[]> body = enqueue(newClient.newCall(new Request.Builder().url(startedServer.url("/moved")).build()), () -> {
            assertOnlySample(OK_200);
            // The stream stays open for hours, and then breaks.
            clock.add(Duration.ofHours(3));
            newClient.dispatcher().cancelAll();
        });

        assertFailsWithAnIoException(body);
        assertThat(assertOnlySample(OK_200).totalTime(SECONDS)).isEqualTo(4.0);
        assertOnlyCount(CallOutcome.SUCCESS);
    }

    @Test
    void timer_withRequestTags_carriesTheServiceTheStatusAndTheRequestTagsOnly() throws IOException {
        execute(createClientRespondingWith(OK_200), TAGGED_REQUEST);

        assertOnlySampleCarriesTheRequestTags();
    }

    @Test
    void timer_ofAClonedCall_carriesTheTagsOfTheOriginalRequest() throws IOException {
        closeIfNotNull(createClientRespondingWith(OK_200).newCall(TAGGED_REQUEST).clone().execute());

        assertOnlySampleCarriesTheRequestTags();
    }

    @Test
    void timer_withoutRequestTags_carriesTheServiceAndTheStatusOnly() throws IOException {
        execute(createClientRespondingWith(OK_200), UNTAGGED_REQUEST);

        assertThat(assertOnlySample(OK_200).getId().getTags())
                .containsExactlyInAnyOrder(Tag.of(HttpClientFactory.SERVICE_TAG, SERVICE), Tag.of(HttpClientFactory.STATUS_TAG, Integer.toString(OK_200)));
    }

    /// Creates a client whose innermost interceptor responds to every request, so that the client opens no connection.
    private OkHttpClient createClientRespondingWith(int code) {
        return createClient(builder -> builder.addInterceptor(chain -> response(chain.request(), code, "{}")));
    }

    private OkHttpClient createClient(Consumer<? super OkHttpClient.Builder> customiser) {
        OkHttpClient newClient = factory.newClient(SERVICE, customiser);
        client = newClient;
        return newClient;
    }

    /// Creates a client whose innermost interceptor cancels each call and then returns a 200 response to the call.
    ///
    /// @param streaming    `true` if [HttpClientFactory#newStreamingClient] creates the client; `false` if [HttpClientFactory#newClient] does
    /// @param cancellation cancels the call that the interceptor passes
    private OkHttpClient createClientCancellingEachCall(boolean streaming, Consumer<? super Call> cancellation) {
        Consumer<OkHttpClient.Builder> customiser = builder -> builder.addInterceptor(chain -> {
            cancellation.accept(chain.call());
            return response(chain.request(), OK_200, "{}");
        });
        OkHttpClient newClient = streaming ? factory.newStreamingClient(SERVICE, customiser) : factory.newClient(SERVICE, customiser);
        client = newClient;
        return newClient;
    }

    /// Executes a call and reads the whole body of the response.
    private static void execute(OkHttpClient client, Request request) throws IOException {
        try (Response response = client.newCall(request).execute()) {
            response.body().bytes();
        }
    }

    /// Enqueues `call` and reads the whole body of the response.
    ///
    /// @param beforeBodyRead runs on the thread that delivers the response, before that thread reads the body
    /// @return the body, or the failure of the call or of the reading of the body
    private static CompletableFuture<byte[]> enqueue(Call call, Runnable beforeBodyRead) {
        var body = new CompletableFuture<byte[]>();
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call failedCall, IOException e) {
                body.completeExceptionally(e);
            }

            @Override
            public void onResponse(Call completedCall, Response response) {
                try (response) {
                    beforeBodyRead.run();
                    body.complete(response.body().bytes());
                } catch (IOException | RuntimeException | AssertionError e) {
                    body.completeExceptionally(e);
                }
            }
        });
        return body;
    }

    /// @return a network interceptor that makes the exchange of one request and one response take `duration`
    private Interceptor createInterceptorAdvancingClockBy(Duration duration) {
        return chain -> {
            Response response = chain.proceed(chain.request());
            clock.add(duration);
            return response;
        };
    }

    private LoopbackHttpServer startServer() {
        LoopbackHttpServer startedServer = LoopbackHttpServer.start();
        server = startedServer;
        return startedServer;
    }

    private static HttpHandler redirectTo(String path) {
        return exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add(LOCATION, path);
                exchange.sendResponseHeaders(MOVED_PERMANENTLY_301, -1);
            }
        };
    }

    private void respondWithAnEndlessBody(HttpExchange exchange) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(OK_200, 0);
            OutputStream body = exchange.getResponseBody();
            body.write("data: first\n\n".getBytes(StandardCharsets.UTF_8));
            body.flush();
            asUnchecked(() -> assertThat(testEnd.await(30, SECONDS)).as("the test ended").isTrue());
        }
    }

    /// Creates a socket that accepts connections and never responds.
    private static ServerSocket createSilentServer() throws IOException {
        return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    private static Request createRequestTo(ServerSocket silentServer) {
        return new Request.Builder().url("http://127.0.0.1:" + silentServer.getLocalPort() + "/").build();
    }

    private static void assertFailsWithAnIoException(CompletableFuture<byte[]> body) {
        assertThat(body).failsWithin(COMPLETION_TIMEOUT).withThrowableThat().withCauseInstanceOf(IOException.class);
    }

    private void assertOnlySampleCarriesTheRequestTags() {
        assertThat(assertOnlySample(OK_200).getId().getTags())
                .containsExactlyInAnyOrder(Tag.of(HttpClientFactory.SERVICE_TAG, SERVICE),
                                           Tag.of(HttpClientFactory.STATUS_TAG, Integer.toString(OK_200)),
                                           Tag.of(Kind.KEY, Kind.PRIMARY.metricTagValue()));
    }

    /// Asserts that the timer holds one sample, whose status is `code`.
    ///
    /// @return the timer of that sample
    private Timer assertOnlySample(int code) {
        return assertOnlySample(Integer.toString(code));
    }

    /// Asserts that the timer holds one sample, whose status is `status`.
    ///
    /// @return the timer of that sample
    private Timer assertOnlySample(String status) {
        Timer timer = meterRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timer();
        assertThat(meterRegistry.get(HttpClientFactory.REQUEST_TIMER_NAME).timers()).singleElement().satisfies(onlyTimer -> {
            assertThat(onlyTimer.getId().getTag(HttpClientFactory.STATUS_TAG)).isEqualTo(status);
            assertThat(onlyTimer.count()).isEqualTo(1);
        });
        return timer;
    }

    /// Asserts that the counters hold one call, whose outcome is `expectedOutcome`.
    private void assertOnlyCount(CallOutcome expectedOutcome) {
        assertThat(CallOutcome.values()).allSatisfy(outcome -> assertThat(callCount(outcome)).isEqualTo(outcome == expectedOutcome ? 1 : 0));
    }

    private void assertNothingRecorded() {
        assertThat(meterRegistry.find(HttpClientFactory.REQUEST_TIMER_NAME).timers()).isEmpty();
        assertThat(CallOutcome.values()).allSatisfy(outcome -> assertThat(callCount(outcome)).isZero());
    }

    private double callCount(CallOutcome outcome) {
        return meterRegistry.get(HttpClientFactory.CALL_COUNTER_NAME)
                            .tags(HttpClientFactory.SERVICE_TAG, SERVICE, HttpClientFactory.OUTCOME_TAG, outcome.tagValue())
                            .counter()
                            .count();
    }

    private enum Kind implements HttpRequestMetricTag {
        PRIMARY;

        static final String KEY = "kind";

        @Override
        public String metricTagKey() {
            return KEY;
        }

        @Override
        public String metricTagValue() {
            return "primary";
        }
    }
}
