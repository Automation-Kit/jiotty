package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.async.ExecutorFactoryImpl;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.net.LoopbackPorts;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import okhttp3.OkHttpClient;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LocalLoginOAuth2TokenManagerTest {
    private static final String API_NAME = "TestApi";

    private final ProgrammableClock clock = new ProgrammableClock();
    private final int callbackPort = LoopbackPorts.findFreeLoopbackPort();
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient httpClient;
    private LocalLoginOAuth2TokenManager tokenManager;
    private SchedulingExecutor liveExecutor;
    private HttpClient browser;
    private LogCapture log;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(OAuth2TokenManagerImpl.httpClientServiceName(API_NAME))).thenReturn(httpClient);
    }

    @AfterEach
    void tearDown() {
        if (tokenManager != null) {
            tokenManager.stop();
            clock.tick();
        }
        closeIfNotNull(liveExecutor, browser, log);
    }

    @Test
    void stopWithTheLoginUnfinished_releasesTheCallbackPort() {
        startTokenManager(clock.createSingleThreadedSchedulingExecutor("oauth2"));
        assertThatThrownBy(this::bindCallbackPort).isInstanceOf(BindException.class);

        tokenManager.stop();
        clock.tick();

        assertThatCode(this::bindCallbackPort).doesNotThrowAnyException();
    }

    @Test
    void loginCompleted_releasesTheCallbackPort() {
        stubCalls(httpClient, request -> response(request, OK_200, """
                                                                   {"access_token": "at", "refresh_token": "rt", "expires_in": 3600,
                                                                    "token_type": "Bearer"}"""));
        startTokenManager(clock.createSingleThreadedSchedulingExecutor("oauth2"));

        tokenManager.onNewAuthCode("test-code", "http://localhost:" + callbackPort + "/callback");
        clock.tick();

        assertThatCode(this::bindCallbackPort).doesNotThrowAnyException();
    }

    @Test
    void loginUrl_carriesTheExtraLoginParameters() {
        log = LogCapture.capture(LocalLoginOAuth2TokenManager.class, Level.INFO);

        startTokenManager(clock.createSingleThreadedSchedulingExecutor("oauth2"));

        assertThat(log.lines()).anySatisfy(line -> assertThat(line.message()).contains("http://login-host/login?", "&prompt=select+account"));
    }

    @Test
    void callback_logsTheParameterNamesAndNotTheAuthCode() {
        stubCalls(httpClient, _ -> null);
        // the callback server needs a live executor: a request arrives on a thread of the server, at a time that the test does not control
        liveExecutor = new ExecutorFactoryImpl().createSingleThreadedSchedulingExecutor("oauth2");
        startTokenManager(liveExecutor);
        log = LogCapture.capture(LocalLoginOAuth2TokenManager.class, Level.INFO);
        browser = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + callbackPort + "/callback?code=secret-code&scope=test-scope")).build();

        assertThat(browser.sendAsync(request, HttpResponse.BodyHandlers.ofString()))
                .succeedsWithin(Duration.ofSeconds(10))
                .satisfies(response -> assertThat(response.statusCode()).isEqualTo(OK_200));

        assertThat(log.lines()).anySatisfy(line -> assertThat(line.message()).contains("callback received", "[code, scope]"))
                               .allSatisfy(line -> assertThat(line.text()).noneMatch(text -> text.contains("secret-code")));
    }

    private void bindCallbackPort() throws IOException {
        closeIfNotNull(new ServerSocket(callbackPort, 0, InetAddress.getLoopbackAddress()));
    }

    private void startTokenManager(SchedulingExecutor executor) {
        tokenManager = new LocalLoginOAuth2TokenManager(() -> executor,
                                                        clock,
                                                        new InMemoryVarStore(),
                                                        "test-client-id",
                                                        Optional.of("test-client-secret"),
                                                        API_NAME,
                                                        "http://token-host/token",
                                                        Optional.empty(),
                                                        "test-scope",
                                                        "http://login-host/login",
                                                        Optional.of(callbackPort),
                                                        Map.of("prompt", "select account"),
                                                        httpClientFactory);
        tokenManager.start();
    }
}
