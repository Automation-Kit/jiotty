package net.yudichev.jiotty.connector.expopush;

import com.fasterxml.jackson.databind.JsonNode;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static com.google.common.util.concurrent.MoreExecutors.newDirectExecutorService;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.common.rest.RestClients.WITHHELD_BODY;
import static net.yudichev.jiotty.connector.expopush.ExpoPushSenderImpl.DEVICE_NOT_REGISTERED;
import static net.yudichev.jiotty.connector.expopush.ExpoPushSenderImpl.GET_RECEIPTS_PATH;
import static net.yudichev.jiotty.connector.expopush.ExpoPushSenderImpl.MAX_MESSAGES_PER_SEND;
import static net.yudichev.jiotty.connector.expopush.ExpoPushSenderImpl.RECEIPT_POLL_DELAY;
import static net.yudichev.jiotty.connector.expopush.ExpoPushSenderImpl.SEND_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExpoPushSenderImplTest {
    private static final String TOKEN_A = "ExponentPushToken[aaa]";
    private static final String TOKEN_B = "ExponentPushToken[bbb]";
    private static final String BASE_URL = "http://expo.test";
    private static final Duration NO_WAIT = Duration.ZERO;
    private static final Instant START = Instant.parse("2026-04-15T10:00:00Z");

    @Mock
    private ExpoPushEventListener listener;
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient httpClient;
    @Captor
    private ArgumentCaptor<String> errorCaptor;

    private ProgrammableClock clock;
    private List<CapturedRequest> capturedRequests;
    private Deque<CompletableFuture<JsonNode>> cannedResponses;
    private ExpoPushSenderImpl sender;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock().withMdc();
        clock.setTimeAndTick(START);
        capturedRequests = new ArrayList<>();
        cannedResponses = new ArrayDeque<>();
    }

    @AfterEach
    void tearDown() {
        if (sender != null) {
            sender.stop();
        }
    }

    @Test
    void send_postsCorrectJsonAndCompletesWithoutErrors() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-1"))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        assertThat(capturedRequests).hasSize(1);
        CapturedRequest request = capturedRequests.getFirst();
        assertThat(request.url()).isEqualTo(BASE_URL + SEND_PATH);
        assertThat(request.bearerToken()).isEmpty();
        var body = Json.parse(request.body(), JsonNode.class);
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(1);
        JsonNode message = body.get(0);
        assertThat(message.get("to").asText()).isEqualTo(TOKEN_A);
        assertThat(message.get("title").asText()).isEqualTo("hello");
        assertThat(message.get("body").asText()).isEqualTo("world");
        assertThat(message.get("data").get("category").asText()).isEqualTo("PLUG_IN");
        assertThat(message.get("channelId").asText()).isEqualTo("default");
        assertThat(message.get("ttl").asInt()).isEqualTo(3600);
        assertThat(message.has("interruptionLevel")).isFalse();
        assertThat(message.has("priority")).isFalse();

        verifyNoInteractions(listener);
    }

    @ParameterizedTest
    @CsvSource({
            "ACTIVE, active",
            "CRITICAL, critical",
            "PASSIVE, passive",
            "TIME_SENSITIVE, time-sensitive"
    })
    void send_postsInterruptionLevelAsExpoSpellsIt(ExpoPushInterruptionLevel interruptionLevel, String expectedValue) {
        JsonNode message = sendAndCapture(messageFor(TOKEN_A).withInterruptionLevel(interruptionLevel));

        assertThat(message.get("interruptionLevel").asText()).isEqualTo(expectedValue);
    }

    @ParameterizedTest
    @CsvSource({
            "DEFAULT, default",
            "NORMAL, normal",
            "HIGH, high"
    })
    void send_postsPriorityAsExpoSpellsIt(ExpoPushPriority priority, String expectedValue) {
        JsonNode message = sendAndCapture(messageFor(TOKEN_A).withPriority(priority));

        assertThat(message.get("priority").asText()).isEqualTo(expectedValue);
    }

    private JsonNode sendAndCapture(ExpoPushMessage message) {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-1"))));

        assertThat(sendAndTick(message)).succeedsWithin(NO_WAIT);

        return Json.parse(capturedRequests.getFirst().body(), JsonNode.class).get(0);
    }

    @Test
    void send_emptyList_completesWithoutHttpCall() {
        startSender(Optional.empty());

        assertThat(sender.send(List.of())).succeedsWithin(NO_WAIT);

        assertThat(capturedRequests).isEmpty();
        verifyNoInteractions(listener);
    }

    @Test
    void send_oversized_throws() {
        startSender(Optional.empty());
        List<ExpoPushMessage> oversized = Collections.nCopies(MAX_MESSAGES_PER_SEND + 1, messageFor(TOKEN_A));

        assertThatThrownBy(() -> sender.send(oversized)).isInstanceOf(IllegalArgumentException.class);
        assertThat(capturedRequests).isEmpty();
        verifyNoInteractions(listener);
    }

    @Test
    void send_ticketDeviceNotRegistered_firesOnDeadToken() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data",
                                                                            List.of(errorTicket("not registered", DEVICE_NOT_REGISTERED))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        verify(listener).onDeadToken(TOKEN_A);
        verifyNoMoreInteractions(listener);
    }

    @Test
    void send_ticketOtherError_firesOnUnexpectedError() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data",
                                                                            List.of(errorTicket("rate limit for " + TOKEN_A,
                                                                                                "MessageRateExceeded"))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).contains("MessageRateExceeded").doesNotContain(TOKEN_A);
        verifyNoMoreInteractions(listener);
    }

    @ParameterizedTest
    @MethodSource
    void send_unexpectedResponseShape_reportsTheShapeWithoutTheContent(Object responseBody, String expectedShape) {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(responseBody)));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).isEqualTo("Unexpected Expo send response shape for 1 messages: " + expectedShape);
        verifyNoMoreInteractions(listener);
    }

    static Stream<Arguments> send_unexpectedResponseShape_reportsTheShapeWithoutTheContent() {
        return Stream.of(
                arguments(Map.of("message", TOKEN_A), "no data"),
                arguments(Map.of("data", TOKEN_A), "data is STRING with 0 elements"),
                arguments(Map.of("data", List.of(TOKEN_A, TOKEN_B)), "data is ARRAY with 2 elements")
        );
    }

    @ParameterizedTest
    @MethodSource
    void send_expoRejectsTheRequest_failsWithTheErrorCodeAlone(String responseBody, String expectedDetail) {
        List<Request> requests = stubCalls(httpClient, request -> response(request, BAD_REQUEST_400, responseBody));
        startSenderOverHttp(Optional.of("secret-token"));

        assertThat(sendAndTick(messageFor(TOKEN_A))).failsWithin(NO_WAIT)
                                                    .withThrowableThat()
                                                    .withMessageContaining(expectedDetail)
                                                    .withMessageNotContaining(TOKEN_A);

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.url()).hasToString(BASE_URL + SEND_PATH);
            assertThat(request.header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + "secret-token");
            assertThat(bodyOf(request)).contains(TOKEN_A);
        });
        verifyNoInteractions(listener);
    }

    static Stream<Arguments> send_expoRejectsTheRequest_failsWithTheErrorCodeAlone() {
        return Stream.of(
                arguments(Json.stringify(Map.of("errors", List.of(Map.of("code", "PUSH_TOO_MANY_EXPERIENCE_IDS",
                                                                         "message", "too many experiences for " + TOKEN_A)))),
                          "PUSH_TOO_MANY_EXPERIENCE_IDS"),
                arguments("a proxy's error page about " + TOKEN_A, WITHHELD_BODY)
        );
    }

    @Test
    void send_overHttpWithoutAnAccessToken_sendsNoAuthorizationHeader() {
        List<Request> requests = stubCalls(httpClient, request -> response(request, OK_200, okSendResponse(List.of("rcpt-1")).toString()));
        startSenderOverHttp(Optional.empty());

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        assertThat(requests).singleElement().satisfies(request -> assertThat(request.header(AUTHORIZATION)).isNull());
        verifyNoInteractions(listener);
    }

    @Test
    void send_ticketOkWithoutId_doesNotScheduleReceiptPoll() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data",
                                                                            List.of(Map.of("status", "ok"))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        assertThat(capturedRequests).hasSize(1);
        verifyNoInteractions(listener);
    }

    @Test
    void send_ticketUnknownStatus_ignoredSilently() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data",
                                                                            List.of(Map.of("status", "queued"))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        assertThat(capturedRequests).hasSize(1);
        verifyNoInteractions(listener);
    }

    @Test
    void receipts_nonObjectData_firesOnUnexpectedError() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", List.of()))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).contains("Unexpected Expo receipts response shape");
        verifyNoMoreInteractions(listener);
    }

    @Test
    void receipts_missingTicketId_ignoredSilently() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", Map.of()))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        assertThat(capturedRequests).hasSize(2);
        verifyNoInteractions(listener);
    }

    @Test
    void send_httpFailure_propagatesToFuture() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.failedFuture(new IOException("boom")));

        assertThat(sendAndTick(messageFor(TOKEN_A)))
                .failsWithin(NO_WAIT)
                .withThrowableThat()
                .withCauseInstanceOf(IOException.class);
        verifyNoInteractions(listener);
    }

    @Test
    void send_okTickets_polledAfterDelay_andDeadReceiptFiresOnDeadToken() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A", "rcpt-B"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", Map.of(
                "rcpt-A", Map.of("status", "ok"),
                "rcpt-B", errorTicket("not registered", DEVICE_NOT_REGISTERED))))));

        assertThat(sendAndTick(messageFor(TOKEN_A), messageFor(TOKEN_B))).succeedsWithin(NO_WAIT);
        assertThat(capturedRequests).hasSize(1);

        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        assertThat(capturedRequests).hasSize(2);
        CapturedRequest receiptsRequest = capturedRequests.get(1);
        assertThat(receiptsRequest.url()).isEqualTo(BASE_URL + GET_RECEIPTS_PATH);
        assertThat(Json.parse(receiptsRequest.body(), JsonNode.class).get("ids")).hasSize(2);
        verify(listener).onDeadToken(TOKEN_B);
        verifyNoMoreInteractions(listener);
    }

    @Test
    void send_okTickets_otherReceiptError_firesOnUnexpectedError() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", Map.of(
                "rcpt-A", errorTicket("server bug", "InternalServerError"))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).contains("InternalServerError");
        verifyNoMoreInteractions(listener);
    }

    @Test
    void receipts_unexpectedResponseShape_firesOnUnexpectedError() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of())));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).contains("Unexpected Expo receipts response shape");
        verifyNoMoreInteractions(listener);
    }

    @Test
    void receipts_httpFailure_firesOnUnexpectedError() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.failedFuture(new IOException("boom")));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);

        verify(listener).onUnexpectedError(errorCaptor.capture());
        assertThat(errorCaptor.getValue()).contains("Expo receipts poll failed");
        verifyNoMoreInteractions(listener);
    }

    @Test
    void accessToken_setsBearerToken_onSendAndPoll() {
        startSender(Optional.of("secret-token"));
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", Map.of(
                "rcpt-A", Map.of("status", "ok"))))));

        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        assertThat(capturedRequests.get(0).bearerToken()).contains("secret-token");

        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);
        assertThat(capturedRequests.get(1).bearerToken()).contains("secret-token");
        verifyNoInteractions(listener);
    }

    @Test
    void receipts_listenerThrows_theFailureReachesTheExecutor() {
        startSender(Optional.empty());
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(CompletableFuture.completedFuture(jsonOf(Map.of("data", Map.of("rcpt-A", errorTicket("not registered", DEVICE_NOT_REGISTERED))))));
        var bug = new IllegalStateException("bug");
        doThrow(bug).when(listener).onDeadToken(TOKEN_A);
        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);

        assertThatThrownBy(() -> clock.advanceTimeAndTick(RECEIPT_POLL_DELAY)).isSameAs(bug);
    }

    @Test
    void receipts_arrivingAfterStop_areIgnored() {
        startSender(Optional.empty());
        var receipts = new CompletableFuture<JsonNode>();
        cannedResponses.add(CompletableFuture.completedFuture(okSendResponse(List.of("rcpt-A"))));
        cannedResponses.add(receipts);
        assertThat(sendAndTick(messageFor(TOKEN_A))).succeedsWithin(NO_WAIT);
        clock.advanceTimeAndTick(RECEIPT_POLL_DELAY);
        assertThat(capturedRequests).extracting(CapturedRequest::url).containsExactly(BASE_URL + SEND_PATH, BASE_URL + GET_RECEIPTS_PATH);

        sender.stop();
        sender = null;
        receipts.complete(jsonOf(Map.of("data", Map.of("rcpt-A", errorTicket("not registered", DEVICE_NOT_REGISTERED)))));
        clock.tick();

        verifyNoInteractions(listener);
    }

    /// The shutdown of an HTTP client waits for the calls in flight, so a response can arrive while the sender is stopping.
    @Test
    void send_answeredWhileTheSenderIsStopping_isHandled() {
        var tickets = new CompletableFuture<JsonNode>();
        cannedResponses.add(tickets);
        when(httpClientFactory.newClient(ExpoPushSenderImpl.HTTP_SERVICE)).thenReturn(httpClient);
        when(httpClient.dispatcher()).thenAnswer(_ -> {
            tickets.complete(jsonOf(Map.of("data", List.of(errorTicket("not registered", DEVICE_NOT_REGISTERED)))));
            return new Dispatcher(newDirectExecutorService());
        });
        when(httpClient.connectionPool()).thenReturn(new ConnectionPool());
        startSender(Optional.empty(), httpClientFactory);
        CompletableFuture<Void> result = sendAndTick(messageFor(TOKEN_A));

        sender.stop();
        sender = null;
        clock.tick();

        assertThat(result).succeedsWithin(NO_WAIT);
        verify(listener).onDeadToken(TOKEN_A);
    }

    @Test
    void send_afterStop_returnsAFutureThatNeverCompletes() {
        startSender(Optional.empty());
        ExpoPushSenderImpl sender = this.sender;
        sender.stop();
        this.sender = null;

        assertThat(sender.send(List.of(messageFor(TOKEN_A)))).isNotDone();
        assertThat(capturedRequests).isEmpty();
    }

    private CompletableFuture<Void> sendAndTick(ExpoPushMessage... messages) {
        CompletableFuture<Void> result = sender.send(List.of(messages));
        clock.tick();
        return result;
    }

    private void startSender(Optional<String> accessToken) {
        startSender(accessToken, new HttpClientFactoryImpl(Optional.empty()));
    }

    private void startSender(Optional<String> accessToken, HttpClientFactory httpClientFactory) {
        sender = new ExpoPushSenderImpl(clock, listener, accessToken, BASE_URL, httpClientFactory) {
            @Override
            CompletableFuture<JsonNode> postJson(String url, String jsonBody, Optional<String> bearerToken) {
                capturedRequests.add(new CapturedRequest(url, jsonBody, bearerToken));
                CompletableFuture<JsonNode> response = cannedResponses.poll();
                if (response == null) {
                    throw new AssertionError("no canned response for request to " + url);
                }
                return response;
            }
        };
        sender.start();
    }

    /// Starts a sender whose requests go to [OkHttpClient#newCall] of the HTTP client that the test has stubbed.
    private void startSenderOverHttp(Optional<String> accessToken) {
        when(httpClientFactory.newClient(ExpoPushSenderImpl.HTTP_SERVICE)).thenReturn(httpClient);
        sender = new ExpoPushSenderImpl(clock, listener, accessToken, BASE_URL, httpClientFactory);
        sender.start();
    }

    private static ExpoPushMessage messageFor(String token) {
        return ExpoPushMessage.builder()
                              .setToken(token)
                              .setTitle("hello")
                              .setBody("world")
                              .putData("category", "PLUG_IN")
                              .setChannelId("default")
                              .setTtlSeconds(3600)
                              .build();
    }

    private static JsonNode okSendResponse(List<String> receiptIds) {
        List<Map<String, String>> tickets = receiptIds.stream()
                                                      .map(id -> Map.of("status", "ok", "id", id))
                                                      .toList();
        return jsonOf(Map.of("data", tickets));
    }

    private static Map<String, Object> errorTicket(String message, String errorType) {
        return Map.of(
                "status", "error",
                "message", message,
                "details", Map.of("error", errorType));
    }

    private static JsonNode jsonOf(Object payload) {
        return Json.parse(Json.stringify(payload), JsonNode.class);
    }

    private record CapturedRequest(String url, String body, Optional<String> bearerToken) {}
}
