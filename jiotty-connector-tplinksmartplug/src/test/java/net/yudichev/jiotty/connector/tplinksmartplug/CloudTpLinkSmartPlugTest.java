package net.yudichev.jiotty.connector.tplinksmartplug;

import com.fasterxml.jackson.databind.JsonNode;
import net.yudichev.jiotty.appliance.Command;
import net.yudichev.jiotty.appliance.PowerCommand;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.backoff.RecordingRetryableOperationExecutor;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpStatuses;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CloudTpLinkSmartPlugTest {
    private static final String USERNAME = "user@example.com";
    private static final String PASSWORD = "the-password";
    private static final String TERM_ID = "term-id";
    private static final String DEVICE_ID = "device-id";
    private static final String TOKEN = "the-token";
    private static final int STATE_OFF = 0;
    private static final int STATE_ON = 1;

    private final ProgrammableClock clock = new ProgrammableClock();
    private final RecordingRetryableOperationExecutor retryableOperationExecutor = new RecordingRetryableOperationExecutor();
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient client;
    @Mock
    private Dispatcher dispatcher;
    @Captor
    private ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor;
    /// The executor that the plug gives to the dispatcher of the client.
    private ExecutorService clientExecutor;
    /// The token that the server returns to a login. The server rejects a command that carries any other token.
    private String validToken;
    /// The server's response to a login, or `null` when the server returns [#validToken].
    private @Nullable String loginRejectionJson;
    /// The server's response to a command that carries [#validToken].
    private String commandResponseJson;
    /// How many of the next requests get a [HttpStatuses#SERVICE_UNAVAILABLE_503] response.
    private int requestsToReject;
    private List<Request> requests;
    private CloudTpLinkSmartPlug plug;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(eq(CloudTpLinkSmartPlug.HTTP_SERVICE), customiserCaptor.capture())).thenReturn(client);
        validToken = TOKEN;
        commandResponseJson = createPlugResponse(0);
        requests = stubCalls(client, request -> response(request, requestsToReject-- > 0 ? SERVICE_UNAVAILABLE_503 : OK_200, createResponseJson(request)));
        plug = new CloudTpLinkSmartPlug(USERNAME,
                                        PASSWORD,
                                        TERM_ID,
                                        DEVICE_ID,
                                        "plug",
                                        retryableOperationExecutor,
                                        clock,
                                        httpClientFactory);
        plug.start();
        var builder = new OkHttpClient.Builder();
        customiserCaptor.getValue().accept(builder);
        clientExecutor = builder.build().dispatcher().executorService();
        when(client.dispatcher()).thenReturn(dispatcher);
        when(client.connectionPool()).thenReturn(new ConnectionPool());
        when(dispatcher.executorService()).thenReturn(clientExecutor);
    }

    @AfterEach
    void tearDown() {
        if (plug != null) {
            plug.stop();
        }
    }

    @Test
    void start_sendsNoRequest() {
        clock.tick();

        assertThat(requests).isEmpty();
    }

    @Test
    void stop_cancelsTheCallsOfTheClientAndShutsDownTheExecutorOfTheClient() {
        plug.stop();

        verify(dispatcher).cancelAll();
        assertThat(clientExecutor.isShutdown()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"ON, 1", "OFF, 0"})
    void execute_firstCommand_logsInAndSendsTheStateWithTheToken(PowerCommand command, int expectedState) {
        assertThat(execute(command)).succeedsWithin(Duration.ZERO);

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, expectedState));
        assertThat(retryableOperationExecutor.operationNames()).containsExactly("obtain token for plug plug", "set state for plug plug");
    }

    @Test
    void execute_laterCommand_usesTheTokenOfTheEarlierLogin() {
        execute(PowerCommand.ON);

        assertThat(execute(PowerCommand.OFF)).succeedsWithin(Duration.ZERO);

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON),
                                              request -> assertCommand(request, TOKEN, STATE_OFF));
    }

    @Test
    void execute_twoCommandsBeforeTheLoginCompletes_logsInOnceAndSendsTheCommandsInOrder() {
        CompletableFuture<?> onResult = plug.execute(PowerCommand.ON);
        CompletableFuture<?> offResult = plug.execute(PowerCommand.OFF);
        clock.tick();

        assertThat(onResult).succeedsWithin(Duration.ZERO);
        assertThat(offResult).succeedsWithin(Duration.ZERO);
        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON),
                                              request -> assertCommand(request, TOKEN, STATE_OFF));
    }

    @Test
    void execute_cloudRejectsTheTokenOfAnEarlierLogin_logsInAgainAndResendsTheCommand() {
        execute(PowerCommand.ON);
        validToken = "the-next-token";

        assertThat(execute(PowerCommand.OFF)).succeedsWithin(Duration.ZERO);

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON),
                                              request -> assertCommand(request, TOKEN, STATE_OFF),
                                              CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, validToken, STATE_OFF));
    }

    @Test
    void execute_cloudRejectsTheCommandWithANewToken_failsWithTheCodeAndTheMessageAlone() {
        commandResponseJson = """
                              {"error_code": -20571, "msg": "Device is offline", "result": {"token": "secret"}}""";

        assertThat(execute(PowerCommand.ON)).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .withMessageEndingWith("The TP-Link cloud rejected the request with error code -20571: Device is offline");

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON));
    }

    @Test
    void execute_plugRejectsTheCommand_failsWithTheCodeOfThePlug() {
        execute(PowerCommand.ON);
        commandResponseJson = createPlugResponse(-3);

        assertThat(execute(PowerCommand.OFF)).failsWithin(Duration.ZERO)
                                             .withThrowableThat()
                                             .withMessageEndingWith("The plug rejected the command with error code -3");

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON),
                                              request -> assertCommand(request, TOKEN, STATE_OFF));
    }

    @Test
    void execute_loginIsRejected_failsAndTheNextCommandLogsInAgain() {
        loginRejectionJson = """
                             {"error_code": -20601, "msg": "Incorrect email or password"}""";

        assertThat(execute(PowerCommand.ON)).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .withMessageContaining("Incorrect email or password");
        assertThat(requests).singleElement().satisfies(CloudTpLinkSmartPlugTest::assertLogin);

        loginRejectionJson = null;
        assertThat(execute(PowerCommand.ON)).succeedsWithin(Duration.ZERO);

        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON));
    }

    @Test
    void execute_loginResponseWithoutAnErrorCode_failsWithoutTheTokenInTheMessage() {
        loginRejectionJson = "{\"result\": {\"token\": \"" + TOKEN + "\"}}";

        assertThat(execute(PowerCommand.ON)).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .withMessageContaining("error_code")
                                            .withMessageNotContaining(TOKEN);
    }

    @Test
    void execute_requestFails_failsWithoutTheTokenInTheMessageAndKeepsTheToken() {
        execute(PowerCommand.ON);
        requestsToReject = 1;

        assertThat(execute(PowerCommand.OFF)).failsWithin(Duration.ZERO)
                                             .withThrowableThat()
                                             .withMessageContaining("503")
                                             .withMessageNotContaining(TOKEN);

        assertThat(execute(PowerCommand.ON)).succeedsWithin(Duration.ZERO);
        assertThat(requests).satisfiesExactly(CloudTpLinkSmartPlugTest::assertLogin,
                                              request -> assertCommand(request, TOKEN, STATE_ON),
                                              request -> assertCommand(request, TOKEN, STATE_OFF),
                                              request -> assertCommand(request, TOKEN, STATE_ON));
    }

    @Test
    void execute_unsupportedCommand_failsWithoutARequest() {
        assertThat(execute(UnsupportedCommand.INSTANCE)).failsWithin(Duration.ZERO)
                                                        .withThrowableThat()
                                                        .withMessageContaining("is not supported");

        assertThat(requests).isEmpty();
    }

    @Test
    void execute_afterStop_returnsAFutureThatNeverCompletes() {
        plug.stop();

        CompletableFuture<?> result = plug.execute(PowerCommand.ON);
        clock.tick();

        assertThat(result).isNotDone();
    }

    private CompletableFuture<?> execute(Command<?> command) {
        CompletableFuture<?> result = plug.execute(command);
        clock.tick();
        return result;
    }

    private String createResponseJson(Request request) {
        if ("login".equals(Json.parse(bodyOf(request)).path("method").asText())) {
            return loginRejectionJson == null ? "{\"error_code\": 0, \"result\": {\"token\": \"" + validToken + "\"}}" : loginRejectionJson;
        }
        return validToken.equals(request.url().queryParameter("token")) ? commandResponseJson : """
                                                                                                {"error_code": -20651, "msg": "Token expired"}""";
    }

    /// @param errorCode the plug's own error code, `0` for a command that the plug has carried out
    private static String createPlugResponse(int errorCode) {
        return """
               {"error_code": 0, "result": {"responseData": "{\\"system\\":{\\"set_relay_state\\":{\\"err_code\\":%s}}}"}}""".formatted(errorCode);
    }

    private static void assertLogin(Request request) {
        JsonNode body = Json.parse(bodyOf(request));
        assertThat(body.path("method").asText()).isEqualTo("login");
        assertThat(body.path("params").path("cloudUserName").asText()).isEqualTo(USERNAME);
        assertThat(body.path("params").path("cloudPassword").asText()).isEqualTo(PASSWORD);
    }

    private static void assertCommand(Request request, String token, int state) {
        assertThat(request.url().queryParameter("token")).isEqualTo(token);
        assertThat(request.url().queryParameter("termID")).isEqualTo(TERM_ID);
        JsonNode body = Json.parse(bodyOf(request));
        assertThat(body.path("method").asText()).isEqualTo("passthrough");
        assertThat(body.path("params").path("deviceId").asText()).isEqualTo(DEVICE_ID);
        assertThat(body.path("params").path("requestData").asText()).isEqualTo("{\"system\":{\"set_relay_state\":{\"state\":" + state + "}}}");
    }

    private enum UnsupportedCommand implements Command<UnsupportedCommand> {
        INSTANCE;

        @Override
        public <U> Optional<U> accept(Visitor<U> visitor) {
            return Optional.empty();
        }
    }
}
