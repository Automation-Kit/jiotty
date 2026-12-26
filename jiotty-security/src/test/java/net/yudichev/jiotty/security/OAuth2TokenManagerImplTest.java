package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import net.yudichev.jiotty.common.rest.OkHttpStubs;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.common.testutil.LogCapture.CapturedLine;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.formValuesByFieldName;
import static net.yudichev.jiotty.security.GrantRevocation.INVALID_TOKEN_ERROR;
import static net.yudichev.jiotty.security.GrantRevocation.TOKEN_PARAM;
import static net.yudichev.jiotty.security.GrantRevocation.TOKEN_TYPE_HINT_PARAM;
import static net.yudichev.jiotty.security.OAuth2TokenManagerImpl.CREDENTIAL_DEAD_ERRORS;
import static net.yudichev.jiotty.security.OAuth2TokenManagerImpl.REFRESH_TOKEN;
import static net.yudichev.jiotty.security.OAuth2TokenManagerImpl.TOKEN_RETRY_INITIAL_INTERVAL;
import static net.yudichev.jiotty.security.OAuth2TokenManagerImpl.TOKEN_RETRY_MAX_ELAPSED_TIME;
import static net.yudichev.jiotty.security.StoredGrantRevoker.Result.REFUSED;
import static net.yudichev.jiotty.security.StoredGrantRevoker.Result.UNREACHABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class OAuth2TokenManagerImplTest {
    private static final String CLIENT_ID = "test-client-id";
    private static final String CLIENT_SECRET = "test-client-secret";
    private static final String API_NAME = "TestApi";
    private static final String SCOPE = "test-scope";
    private static final String TOKEN_URL = "http://token-host/token";
    private static final String REVOCATION_URL = "http://token-host/revoke";
    private static final String VAR_STORE_KEY = API_NAME + "Oauth2Token_" + CLIENT_ID + "_" + SCOPE;
    private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");
    /// Sentinel stub: the enqueue answer delivers it as an okhttp transport failure ([Callback#onFailure]) rather than an HTTP response.
    private static final FakeResponse TRANSPORT_FAILURE = new FakeResponse(-1, "");
    private static final String LEAKED_TOKEN = "eyJhbGciOiJSUzI1NiJ9.leakedTokenPayload";

    private final ProgrammableClock clock = new ProgrammableClock();
    private final InMemoryVarStore varStore = new InMemoryVarStore();
    // Every Request the manager sends, in order, so tests can assert form params / URL on what was actually sent.
    private final List<Request> requestLog = new ArrayList<>();
    // The token-endpoint responses delivered to successive requests; the last entry is reused once exhausted, so a streak of retries keeps getting it.
    private final List<FakeResponse> responses = new ArrayList<>();
    // Auth states the manager publishes, captured in order (the manager runs on the single-threaded ProgrammableClock executor, so a plain list is safe).
    private final List<AuthState> authStates = new ArrayList<>();
    private final List<OauthAccessToken> tokensSetDuringStart = new ArrayList<>();
    private final List<OauthAccessToken> tokensSetAfterStart = new ArrayList<>();
    private int responseIndex;
    private Optional<String> revocationUrl = Optional.of(REVOCATION_URL);
    // Set while the manager is starting, and by the stopped-manager test. The test captures the okhttp callback and answers the callback later, so the
    // response arrives after start() returns. The real async okhttp call likewise never completes in the middle of doStart.
    private boolean captureOnly;
    private @Nullable Callback pendingCallback;
    private @Nullable Request pendingRequest;
    @Mock
    private OkHttpClient httpClient;
    @Mock
    private Call call;
    private OAuth2TokenManagerImpl tokenManager;

    @BeforeEach
    void setUp() {
        clock.setTimeAndTick(NOW);
        // Each newCall records the request and returns the shared Call; its enqueue answers with the next stubbed response (synchronously by default, or
        // captured for later when captureOnly is set). lenient(): the valid-stored-token test makes no HTTP call and so never exercises these stubs.
        lenient().when(httpClient.newCall(any())).thenAnswer(invocation -> {
            requestLog.add(invocation.getArgument(0));
            return call;
        });
        lenient().doAnswer(invocation -> {
            Callback callback = invocation.getArgument(0);
            Request request = requestLog.getLast();
            if (captureOnly) {
                pendingCallback = callback;
                pendingRequest = request;
            } else {
                deliver(callback, request);
            }
            return null;
        }).when(call).enqueue(any());
    }

    @Test
    void storedTokenKey_isTheKeyTheManagerStoresItsTokenUnder() {
        assertThat(OAuth2TokenManager.storedTokenKey(API_NAME, CLIENT_ID, SCOPE)).isEqualTo(VAR_STORE_KEY);
    }

    @Test
    void httpClientServiceName_isTheApiNameInSnakeCaseWithAnOauth2Suffix() {
        assertThat(OAuth2TokenManagerImpl.httpClientServiceName("GoogleCalendar")).isEqualTo("google_calendar_oauth2");
        assertThat(OAuth2TokenManagerImpl.httpClientServiceName("Miele")).isEqualTo("miele_oauth2");
    }

    @Test
    void constructor_apiNameInUpperCamelCaseWithDigit_isAccepted() {
        assertThat(createTokenManager("TeslaFleet2")).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "miele", "Google Calendar", "Google_Calendar", "Café"})
    void constructor_apiNameNotInUpperCamelCaseAscii_isRejected(String apiName) {
        assertThatThrownBy(() -> createTokenManager(apiName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'" + apiName + "'");
    }

    private OAuth2TokenManagerImpl createTokenManager(String apiName) {
        return new OAuth2TokenManagerImpl(() -> clock.createSingleThreadedSchedulingExecutor("oauth2"),
                                          clock,
                                          varStore,
                                          CLIENT_ID,
                                          Optional.of(CLIENT_SECRET),
                                          apiName,
                                          TOKEN_URL,
                                          revocationUrl,
                                          SCOPE,
                                          false,
                                          new HttpClientFactoryImpl(Optional.empty()));
    }

    @Test
    void authCodeExchange_sendsCorrectFormParamsAndDeliversToken() {
        respondWithToken("test-access-token", "test-refresh-token", 3600);
        startTokenManager();

        tokenManager.onNewAuthCode("auth-code-123", "http://localhost/callback");
        clock.tick();

        assertThat(formValuesByFieldName(soleRequest())).containsEntry("grant_type", "authorization_code")
                                                        .containsEntry("code", "auth-code-123")
                                                        .containsEntry("redirect_uri", "http://localhost/callback")
                                                        .containsEntry("client_id", CLIENT_ID)
                                                        .containsEntry("client_secret", CLIENT_SECRET)
                                                        .doesNotContainKey(REFRESH_TOKEN)
                                                        .doesNotContainKey("code_verifier");
        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("test-access-token"));
    }

    /// An authorisation server responds with a 400 when one user's grant has expired. Such a response is not a failure of the server.
    @Test
    void tokenRequest_carriesBadRequestAsARoutineStatus() {
        respondWithToken("at", "rt", 3600);
        startTokenManager();

        tokenManager.onNewAuthCode("auth-code-123", "http://localhost/callback");
        clock.tick();

        assertThat(soleRequest().tag(RoutineHttpStatuses.class)).isEqualTo(RoutineHttpStatuses.of(BAD_REQUEST_400));
    }

    @Test
    void authCodeExchange_publicClientWithPkce_sendsCodeVerifierAndOmitsSecret() {
        respondWithToken("at", "rt", 3600);
        startTokenManager(Optional.empty());

        tokenManager.onNewAuthCode("auth-code-123", "http://localhost/callback", Optional.of("pkce-verifier"));
        clock.tick();

        assertThat(formValuesByFieldName(soleRequest())).containsEntry("grant_type", "authorization_code")
                                                        .containsEntry("code", "auth-code-123")
                                                        .containsEntry("redirect_uri", "http://localhost/callback")
                                                        .containsEntry("client_id", CLIENT_ID)
                                                        .containsEntry("code_verifier", "pkce-verifier")
                                                        .doesNotContainKey("client_secret");
        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("at"));
    }

    /// The log tells a sign-in that sent a PKCE code verifier from one that sent none, and never carries the verifier itself.
    @ParameterizedTest
    @MethodSource
    void authCodeExchange_logsWhetherAVerifierCameWithTheCode(Optional<String> codeVerifier, String expectedLine) {
        respondWithToken("at", "rt", 3600);
        startTokenManager();

        // The manager's logger is named after its runtime class, which here is the test's subclass.
        try (LogCapture log = LogCapture.capture(tokenManager.getClass(), Level.INFO)) {
            tokenManager.onNewAuthCode("auth-code-123", "http://localhost/callback", codeVerifier);

            assertThat(log.lines()).extracting(CapturedLine::message).contains(expectedLine);
            assertThat(log.lines().stream().flatMap(CapturedLine::text)).noneMatch(text -> text.contains("pkce-verifier"));
        }
    }

    static Stream<Arguments> authCodeExchange_logsWhetherAVerifierCameWithTheCode() {
        return Stream.of(
                arguments(named("with a verifier", Optional.of("pkce-verifier")), "[" + API_NAME + "] auth code received, PKCE code verifier present: true"),
                arguments(named("without one", Optional.empty()), "[" + API_NAME + "] auth code received, PKCE code verifier present: false"));
    }

    @Test
    void refresh_publicClient_omitsClientSecret() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("old-at", "old-rt", NOW.minusSeconds(60)));
        respondWithToken("new-at", "new-rt", 7200);

        startTokenManager(Optional.empty());

        assertThat(formValuesByFieldName(soleRequest())).containsEntry("grant_type", REFRESH_TOKEN)
                                                        .containsEntry(REFRESH_TOKEN, "old-rt")
                                                        .containsEntry("client_id", CLIENT_ID)
                                                        .doesNotContainKey("client_secret");
    }

    @Test
    void authCodeExchange_persistsTokenToVarStore() {
        respondWithToken("at-1", "rt-1", 3600);
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://redirect");
        clock.tick();

        // expires_in=3600, refreshTime = NOW + 3600 * 8 / 10 = NOW + 2880
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY))
                .hasValue(OauthAccessToken.of("at-1", "rt-1", NOW.plusSeconds(2880)));
        // The credential is persisted encrypted at rest, not as plaintext JSON.
        assertThat(varStore.rawStoredValue(VAR_STORE_KEY)).hasValueSatisfying(stored ->
                                                                                      assertThat(EnvelopeEncryption.isEnvelope(stored)).as(
                                                                                              "token stored as encryption envelope").isTrue());
    }

    @Test
    void startupWithValidStoredToken_doesNotHitServer() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));

        startTokenManager();

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("stored-at"));
        assertThat(requestLog).isEmpty();
    }

    @Test
    void startupWithValidStoredToken_setsTheTokenOnTheExecutor() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));

        startTokenManager();

        assertThat(tokensSetDuringStart).isEmpty();
        assertThat(tokensSetAfterStart).extracting(OauthAccessToken::accessToken).containsExactly("stored-at");
    }

    @Test
    void startupWithNoStoredToken_publishesPermanentFailure() {
        // With nothing stored the manager stays dormant until a login supplies an auth code, which is what a permanent failure tells the owning integration.
        startTokenManager();

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.PermanentFailure.class,
                                                           failure -> assertThat(failure.description()).isEqualTo("not authenticated"));
        assertThat(requestLog).isEmpty();
    }

    @Test
    void startupWithNoStoredTokenAndLoginPending_staysTransientUntilTheExchangeSettles() {
        // The owner is about to supply the just-entered login's auth code; a permanent failure here would read as the credentials being rejected and make the
        // owner tear the login down mid-exchange.
        respondWithToken("at", "rt", 3600);
        startTokenManager(Optional.of(CLIENT_SECRET), true);

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.TransientFailure.class,
                                                           failure -> assertThat(failure.description()).isEqualTo("awaiting login"));

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("at"));
    }

    @Test
    void subscriberAttachingAfterStateWasPublished_isGivenTheLatestState() {
        // A subscriber commonly attaches once the manager has already started, so a state published during startup has to reach it.
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        startTokenManager();

        var lateStates = new ArrayList<AuthState>();
        tokenManager.subscribeToAccessTokenState(lateStates::add);
        clock.tick();

        assertThat(lateStates).singleElement()
                              .isInstanceOfSatisfying(AuthState.Success.class, success -> assertThat(success.authInfo()).isEqualTo("stored-at"));
    }

    @Test
    void startupWithExpiredStoredToken_triggersRefresh() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("old-at", "old-rt", NOW.minusSeconds(60)));
        respondWithToken("new-at", "new-rt", 7200);

        startTokenManager();

        assertThat(formValuesByFieldName(soleRequest())).containsEntry("grant_type", REFRESH_TOKEN)
                                                        .containsEntry(REFRESH_TOKEN, "old-rt")
                                                        .containsEntry("client_id", CLIENT_ID)
                                                        .containsEntry("client_secret", CLIENT_SECRET)
                                                        .doesNotContainKey("code")
                                                        .doesNotContainKey("redirect_uri");
        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("new-at"));
    }

    @Test
    void refreshTimeCalculation_refreshesAtEightyPercentOfLifetime() {
        respondWithToken("at", "rt", 1000);
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        // expires_in=1000, refreshTime = NOW + 1000 * 8 / 10 = NOW + 800
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY))
                .hasValue(OauthAccessToken.of("at", "rt", NOW.plusSeconds(800)));
    }

    @Test
    void refreshResponse_withoutRefreshToken_keepsPreviousRefreshToken() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("old-at", "original-rt", NOW.minusSeconds(60)));
        responses.add(new FakeResponse(OK_200, """
                                               {"access_token": "new-at", "expires_in": 3600, "token_type": "Bearer"}"""));

        startTokenManager();

        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY))
                .hasValue(OauthAccessToken.of("new-at", "original-rt", NOW.plusSeconds(2880)));
    }

    @Test
    void tokenTypeValidation_acceptsBearerCaseInsensitive() {
        responses.add(new FakeResponse(OK_200, """
                                               {"access_token": "at", "refresh_token": "rt", "expires_in": 3600, "token_type": "BEARER"}"""));
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("at"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            {"access_token": "at", "refresh_token": "rt", "expires_in": 3600, "token_type": "MAC"}""",
            """
            {"access_token": "at", "refresh_token": "rt", "expires_in": 3600}""",
            """
            {"access_token": "at", "expires_in": 3600, "token_type": "Bearer"}""",
            """
            {"access_token": "at", "refresh_token": "rt", "expires_in": 60, "token_type": "Bearer"}"""})
    void unusableTokenResponse_isATransientFailure(String responseJson) {
        responses.add(new FakeResponse(OK_200, responseJson));
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOf(AuthState.TransientFailure.class);
    }

    /// Every code saying the grant is gone drops the credential on the first response, with no retry: no refresh can satisfy any of them, so retrying only
    /// delays the re-authentication the user has to do.
    @ParameterizedTest
    @MethodSource
    void errorResponse_credentialIsDead_notifiesLoginRequired(String error) {
        respondWith(BAD_REQUEST_400, """
                                     {"error": "%s", "error_description": "Token has been revoked"}""".formatted(error));
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(
                AuthState.PermanentFailure.class,
                permanentFailure -> assertThat(permanentFailure.description()).isEqualTo("Token has been revoked"));
        assertThat(requestLog).as("a dead grant is not retried").hasSize(1);
    }

    private static Stream<Arguments> errorResponse_credentialIsDead_notifiesLoginRequired() {
        return CREDENTIAL_DEAD_ERRORS.stream().map(Arguments::arguments);
    }

    /// A client or deployment fault, not a dead credential: the stored token may be perfectly good, so it is retried rather than dropped.
    @Test
    void errorResponse_otherError_notifiesTransientError() {
        respondWith(BAD_REQUEST_400, """
                                     {"error": "invalid_client", "error_description": "Client authentication failed"}""");
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(
                AuthState.TransientFailure.class,
                transientFailure -> assertThat(transientFailure.description()).isEqualTo("Client authentication failed"));
    }

    @ParameterizedTest
    @MethodSource("failureResponses")
    void tokenRequestFailure_retriesAndRecoversOnNextAttempt(FakeResponse failureResponse) {
        responses.add(failureResponse);
        respondWithToken("at-ok", "rt", 3600);
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();
        assertThat(lastAuthState()).isInstanceOf(AuthState.TransientFailure.class);

        // The retry is scheduled one (randomised) initial interval out; doubling it clears the +50% jitter ceiling so the retry reliably fires.
        clock.advanceTimeAndTick(TOKEN_RETRY_INITIAL_INTERVAL.multipliedBy(2));

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("at-ok"));
        // the endpoint was hit twice: the initial failed attempt and the successful retry
        assertThat(requestLog).hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("failureResponses")
    void tokenRequestFailure_keepsFailing_givesUpWithPermanentFailure(FakeResponse failureResponse) {
        // The endpoint keeps failing the same way, so retries continue until the budget is exhausted; the manager must then escalate to a user-visible
        // permanent failure rather than fall silent with no token and no pending request.
        responses.add(failureResponse);
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();
        assertThat(lastAuthState()).isInstanceOf(AuthState.TransientFailure.class);

        // Advancing well past the retry budget (its max elapsed time) lets the scheduled retries run until one finds the budget exhausted and escalates to a
        // re-auth prompt; doubling the window leaves ample room for the randomised, growing retry intervals to cross the threshold.
        clock.advanceTimeAndTick(TOKEN_RETRY_MAX_ELAPSED_TIME.multipliedBy(2));

        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);
        assertThat(requestLog.size()).as("the failed request was retried before giving up").isGreaterThan(1);
    }

    /// Both shapes of a failed token request that must be retried: a response the manager cannot use (its token is too short-lived to schedule a refresh
    /// before it expires) and a non-`invalid_grant` OAuth error response.
    private static Stream<Arguments> failureResponses() {
        return Stream.of(
                arguments(named("token too short-lived to use", createTokenResponse("at-fail", "rt", 10))),
                arguments(named("non-invalid_grant error response",
                                new FakeResponse(SERVICE_UNAVAILABLE_503,
                                                 """
                                                 {"error": "temporarily_unavailable", "error_description": "Service is temporarily unavailable"}"""))));
    }

    /// A token endpoint's answer carries tokens, so the tokens in one the manager cannot read reach neither the log nor the published auth state, which name
    /// the status and the parser's own exception type instead.
    @ParameterizedTest
    @MethodSource
    void anUnreadableAnswer_logsAndPublishesNoToken(FakeResponse unreadableAnswer) {
        responses.add(unreadableAnswer);
        startTokenManager();

        // The manager's logger is named after its runtime class, which here is the test's subclass.
        try (LogCapture log = LogCapture.capture(tokenManager.getClass(), Level.DEBUG)) {
            tokenManager.onNewAuthCode("code", "http://r");
            clock.tick();

            assertThat(lastAuthState()).isInstanceOfSatisfying(
                    AuthState.TransientFailure.class,
                    transientFailure -> assertThat(transientFailure.description()).doesNotContain(LEAKED_TOKEN)
                                                                                  .contains(String.valueOf(unreadableAnswer.status()))
                                                                                  .containsPattern("Json\\w*Exception"));
            assertThat(log.lines()).isNotEmpty();
            assertThat(log.lines().stream().flatMap(CapturedLine::text)).noneMatch(text -> text.contains(LEAKED_TOKEN));
        }
    }

    static Stream<Arguments> anUnreadableAnswer_logsAndPublishesNoToken() {
        return Stream.of(
                arguments(named("a token answer cut short", new FakeResponse(OK_200, """
                                                                                     {"access_token": "%s", "refresh_token": \"""".formatted(LEAKED_TOKEN)))),
                arguments(named("an error page quoting the request", new FakeResponse(SERVICE_UNAVAILABLE_503,
                                                                                      "<html>refresh_token=%s</html>".formatted(LEAKED_TOKEN)))));
    }

    @Test
    void transportFailure_reportedAsTransientFailure() {
        respondWithTransportFailure();
        startTokenManager();

        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOf(AuthState.TransientFailure.class);
    }

    @Test
    void invalidGrantOnStoredTokenRefresh_clearsStoredTokenSoReconnectStartsClean() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("old-at", "old-rt", NOW.minusSeconds(60)));
        respondWith(BAD_REQUEST_400, """
                                     {"error": "invalid_grant", "error_description": "Token has been expired or revoked."}""");

        // start() refreshes the expired stored token, which Google rejects as invalid_grant
        startTokenManager();

        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);
        // the dead credential is dropped, so a later reconnect's startup finds no token to refresh (no doomed refresh racing the fresh auth-code exchange)
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
    }

    @Test
    void invalidate_dropsStoredTokenAndNotifiesPermanentFailure() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        startTokenManager();
        assertThat(lastAuthState()).isInstanceOf(AuthState.Success.class);

        tokenManager.invalidate("stored-at", "API rejected the token");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(
                AuthState.PermanentFailure.class,
                permanentFailure -> assertThat(permanentFailure.description()).isEqualTo("API rejected the token"));
        // the dropped credential must not be refreshed by a later startup
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
    }

    @Test
    void invalidate_preventsScheduledRefreshFromResurrectingTheCredential() {
        // A valid stored token schedules a refresh at 80% of its lifetime (800s); invalidate() before then must stop that refresh from re-authenticating.
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1000)));
        respondWithToken("refreshed-at", "refreshed-rt", 3600);
        startTokenManager();
        assertThat(requestLog).isEmpty(); // a valid stored token needs no token request at startup

        tokenManager.invalidate("stored-at", "API rejected the token");
        clock.tick();
        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);

        // Advance past the scheduled refresh time: the refresh must not fire (no token request) and the state must stay PermanentFailure.
        clock.advanceTimeAndTick(Duration.ofSeconds(1000));

        assertThat(requestLog).isEmpty();
        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);
    }

    @Test
    void invalidate_cancelsPendingRetrySoItDoesNotResurrectTheCredential() {
        // A valid stored token becomes current and schedules its refresh at the stored refresh time (1000s). That refresh returns a token too short-lived to
        // use, so it fails and a retry is scheduled while the stored token is still current; the second response would succeed if the retry fired. invalidate()
        // against that still-current token must cancel the retry.
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1000)));
        respondWithToken("at-fail", "rt", 10);
        respondWithToken("at-ok", "rt", 3600);
        startTokenManager();
        assertThat(requestLog).isEmpty(); // a valid stored token needs no token request at startup

        clock.advanceTimeAndTick(Duration.ofSeconds(1000)); // fire the scheduled refresh, which fails (too short-lived) and schedules a retry
        assertThat(lastAuthState()).isInstanceOf(AuthState.TransientFailure.class);
        assertThat(requestLog).hasSize(1); // the failed refresh; a retry is now scheduled, and the stored token is still current

        tokenManager.invalidate("stored-at", "API rejected the token");
        clock.tick();
        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);

        // Advancing past the retry delay must NOT fire the cancelled retry: no second request, and the state stays PermanentFailure (the "at-ok" response is
        // never consumed, so the credential is not resurrected).
        clock.advanceTimeAndTick(TOKEN_RETRY_INITIAL_INTERVAL.multipliedBy(2));

        assertThat(requestLog).hasSize(1);
        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);
    }

    @Test
    void invalidate_withNonCurrentToken_isIgnored() {
        // A stale rejection — against a token the manager is no longer holding (here one that was never current) — must not drop the live credential.
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        startTokenManager();
        assertThat(lastAuthState()).isInstanceOf(AuthState.Success.class);

        tokenManager.invalidate("some-other-token", "API rejected a stale token");
        clock.tick();

        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("stored-at"));
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isPresent();
    }

    @Test
    void invalidate_whileAwaitingInitialExchange_isIgnored() {
        // No token has been obtained yet: the auth-code exchange is still in flight (its response is held), so there is no current token. A rejection cannot
        // refer to a live credential and must be a no-op, so it cannot tear down the in-flight exchange — which then completes normally.
        respondWithToken("at", "rt", 3600);
        startTokenManager();

        captureOnly = true;
        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();
        captureOnly = false;

        int statesBeforeInvalidate = authStates.size();
        tokenManager.invalidate("anything", "API rejected the credential");
        clock.tick();
        // the rejection is a no-op, so it publishes nothing and the in-flight exchange survives
        assertThat(authStates).hasSize(statesBeforeInvalidate);

        deliverPending();
        clock.tick();
        assertThat(lastAuthState()).isInstanceOfSatisfying(AuthState.Success.class,
                                                           success -> assertThat(success.authInfo()).isEqualTo("at"));
    }

    @Test
    void stop_cancelsPendingScheduledRefreshSoItDoesNotFireAfterShutdown() {
        // A valid stored token schedules a refresh at 80% of its lifetime; stopping the manager before then must cancel it so it never runs post-shutdown.
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1000)));
        respondWithToken("refreshed-at", "refreshed-rt", 3600);
        startTokenManager();
        assertThat(requestLog).isEmpty(); // a valid stored token needs no token request at startup

        tokenManager.stop();

        // Advance well past the scheduled refresh time: the cancelled refresh must not fire, so no token request is ever made.
        clock.advanceTimeAndTick(Duration.ofSeconds(1000));

        assertThat(requestLog).isEmpty();
    }

    @Test
    void tokenResponseAfterStop_isDroppedWithoutPublishingState() {
        respondWithToken("at", "rt", 3600);
        startTokenManager();

        captureOnly = true;
        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();
        captureOnly = false;
        tokenManager.stop();

        // the in-flight request's callback lands after the component stopped (e.g. the integration was torn down); it must be dropped, not processed
        deliverPending();
        clock.tick();

        assertThat(authStates).noneMatch(AuthState.Success.class::isInstance);
    }

    @Test
    void revoke_deletesStoredTokenAndPostsItsRefreshTokenForRevocation() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        respondWith(OK_200, "");
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).succeedsWithin(Duration.ZERO);
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
        assertThat(soleRequest()).satisfies(request -> {
            assertThat(request.url()).hasToString(REVOCATION_URL);
            assertThat(formValuesByFieldName(request)).isEqualTo(Map.of(TOKEN_PARAM, "stored-rt", TOKEN_TYPE_HINT_PARAM, REFRESH_TOKEN));
        });
        assertThat(lastAuthState()).isInstanceOf(AuthState.PermanentFailure.class);
    }

    @Test
    void revoke_withNoStoredToken_completesWithoutRequest() {
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).succeedsWithin(Duration.ZERO);
        assertThat(requestLog).isEmpty();
    }

    @Test
    void revoke_withNoRevocationEndpoint_onlyDeletesStoredToken() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        revocationUrl = Optional.empty();
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).succeedsWithin(Duration.ZERO);
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
        assertThat(requestLog).isEmpty();
    }

    /// A token the authorisation server no longer recognises leaves no grant to revoke.
    @Test
    void revoke_tokenUnknownToTheServer_completes() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        respondWith(BAD_REQUEST_400, """
                                     {"error": "%s", "error_description": "Token expired or revoked"}""".formatted(INVALID_TOKEN_ERROR));
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).succeedsWithin(Duration.ZERO);
    }

    @ParameterizedTest
    @MethodSource
    void revoke_transientFailure_isRetriedUntilRevoked(FakeResponse transientFailure) {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        responses.add(transientFailure);
        respondWith(OK_200, "");
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();
        assertThat(revocation).isNotDone();
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();

        clock.advanceTimeAndTick(TOKEN_RETRY_INITIAL_INTERVAL.multipliedBy(2));

        assertThat(revocation).succeedsWithin(Duration.ZERO);
        assertThat(requestLog).hasSize(2);
    }

    static Stream<Arguments> revoke_transientFailure_isRetriedUntilRevoked() {
        return Stream.of(arguments(named("server error", new FakeResponse(SERVICE_UNAVAILABLE_503, ""))),
                         arguments(named("rate limited", new FakeResponse(TOO_MANY_REQUESTS_429, ""))),
                         arguments(named("transport failure", TRANSPORT_FAILURE)));
    }

    @Test
    void revoke_persistentServerError_failsOnceTheRetryBudgetIsSpent() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        respondWith(SERVICE_UNAVAILABLE_503, "");
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        // Doubling the budget leaves room for the randomised, growing retry intervals to cross it.
        clock.advanceTimeAndTick(TOKEN_RETRY_MAX_ELAPSED_TIME.multipliedBy(2));

        assertThat(revocation).failsWithin(Duration.ZERO)
                              .withThrowableOfType(ExecutionException.class)
                              .withMessageContaining("did not end the grant: " + UNREACHABLE)
                              .withMessageNotContaining("stored-rt");
        assertThat(requestLog.size()).as("the revocation was retried before giving up").isGreaterThan(1);
    }

    @Test
    void revoke_rejected_failsWithoutRetryingOrNamingTheToken() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        respondWith(BAD_REQUEST_400, """
                                     {"error": "unsupported_token_type"}""");
        startTokenManager();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).failsWithin(Duration.ZERO)
                              .withThrowableOfType(ExecutionException.class)
                              .withMessageContaining("did not end the grant: " + REFUSED)
                              .withMessageNotContaining("stored-rt");
        assertThat(requestLog).hasSize(1);
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
    }

    /// A token exchange already in flight when the credential is revoked brings back a grant of its own, which must be revoked too rather than stored.
    @Test
    void revoke_tokenRequestInFlight_revokesTheGrantItBringsBack() {
        respondWithToken("at", "rt", 3600);
        respondWith(OK_200, "");
        startTokenManager();
        captureOnly = true;
        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();
        captureOnly = false;

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();
        assertThat(revocation).isNotDone();

        deliverPending();
        clock.tick();

        assertThat(revocation).succeedsWithin(Duration.ZERO);
        assertThat(requestLog).hasSize(2);
        assertThat(requestLog.getLast()).satisfies(request -> {
            assertThat(request.url()).hasToString(REVOCATION_URL);
            assertThat(formValuesByFieldName(request)).containsEntry(TOKEN_PARAM, "rt");
        });
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
        assertThat(authStates).noneMatch(AuthState.Success.class::isInstance);
    }

    @Test
    void revoke_thenAuthCode_sendsNoTokenRequest() {
        startTokenManager();

        tokenManager.revoke();
        clock.tick();
        tokenManager.onNewAuthCode("code", "http://r");
        clock.tick();

        assertThat(requestLog).isEmpty();
    }

    /// A value that cannot be read as a token is deleted all the same, but the grant behind it may still be live, so the revocation fails.
    @Test
    void revoke_unreadableStoredToken_isDeletedAndFails() {
        startTokenManager();
        varStore.saveValue(VAR_STORE_KEY, "not-an-encrypted-token");

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).isCompletedExceptionally();
        assertThat(varStore.readValue(String.class, VAR_STORE_KEY)).isEmpty();
    }

    @Test
    void revoke_answerArrivingAfterStop_isDropped() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        respondWith(OK_200, "");
        startTokenManager();
        captureOnly = true;
        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();
        captureOnly = false;

        tokenManager.stop();
        deliverPending();
        clock.tick();

        assertThat(revocation).isNotDone();
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isEmpty();
    }

    @Test
    void revoke_onStoppedManager_neverCompletes() {
        varStore.saveValueEncrypted(VAR_STORE_KEY, OauthAccessToken.of("stored-at", "stored-rt", NOW.plusSeconds(1800)));
        startTokenManager();
        tokenManager.stop();

        CompletableFuture<Void> revocation = tokenManager.revoke();
        clock.tick();

        assertThat(revocation).isNotDone();
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, VAR_STORE_KEY)).isPresent();
    }

    private void startTokenManager() {
        startTokenManager(Optional.of(CLIENT_SECRET));
    }

    private void startTokenManager(Optional<String> clientSecret) {
        startTokenManager(clientSecret, false);
    }

    private void startTokenManager(Optional<String> clientSecret, boolean loginPending) {
        SchedulingExecutor executor = clock.createSingleThreadedSchedulingExecutor(API_NAME + "-oauth2");
        tokenManager = new OAuth2TokenManagerImpl(() -> executor,
                                                  clock,
                                                  varStore,
                                                  CLIENT_ID,
                                                  clientSecret,
                                                  API_NAME,
                                                  TOKEN_URL,
                                                  revocationUrl,
                                                  SCOPE,
                                                  loginPending,
                                                  new HttpClientFactoryImpl(Optional.empty())) {
            @Override
            OkHttpClient createHttpClient() {
                return httpClient;
            }

            @Override
            protected void setCurrentToken(OauthAccessToken accessToken) {
                (captureOnly ? tokensSetDuringStart : tokensSetAfterStart).add(accessToken);
                super.setCurrentToken(accessToken);
            }
        };
        // A token request issued during start() refreshes an expired stored token. The test answers that request only after start() returns, as the real
        // async okhttp call does, so the component is fully started when the response arrives.
        captureOnly = true;
        tokenManager.start();
        captureOnly = false;
        tokenManager.subscribeToAccessTokenState(authStates::add);
        if (pendingCallback != null) {
            deliverPending();
        }
        clock.tick();
    }

    private void deliver(Callback callback, Request request) {
        if (responses.isEmpty()) {
            return;
        }
        FakeResponse response = responses.get(Math.min(responseIndex++, responses.size() - 1));
        asUnchecked(() -> {
            if (response == TRANSPORT_FAILURE) {
                callback.onFailure(call, new IOException("simulated transport failure"));
            } else {
                callback.onResponse(call, OkHttpStubs.response(request, response.status(), response.body()));
            }
        });
    }

    /// Answers the request captured while [#captureOnly] was set (one issued during start, or in the stopped-manager test).
    private void deliverPending() {
        deliver(checkNotNull(pendingCallback), checkNotNull(pendingRequest));
        pendingCallback = null;
        pendingRequest = null;
    }

    private void respondWithToken(String accessToken, String refreshToken, int expiresIn) {
        responses.add(createTokenResponse(accessToken, refreshToken, expiresIn));
    }

    private static FakeResponse createTokenResponse(String accessToken, String refreshToken, int expiresIn) {
        return new FakeResponse(OK_200, """
                                        {"access_token": "%s", "refresh_token": "%s", "expires_in": %d, "token_type": "Bearer"}"""
                .formatted(accessToken, refreshToken, expiresIn));
    }

    private void respondWith(int status, String body) {
        responses.add(new FakeResponse(status, body));
    }

    private void respondWithTransportFailure() {
        responses.add(TRANSPORT_FAILURE);
    }

    private Request soleRequest() {
        assertThat(requestLog).hasSize(1);
        return requestLog.getFirst();
    }

    private AuthState lastAuthState() {
        assertThat(authStates).isNotEmpty();
        return authStates.getLast();
    }

    private record FakeResponse(int status, String body) {}
}
