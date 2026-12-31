package net.yudichev.jiotty.security;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CaseFormat;
import com.google.common.collect.ImmutableSet;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.Either;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.lang.backoff.BackOff;
import net.yudichev.jiotty.common.lang.backoff.ExponentialBackOff;
import net.yudichev.jiotty.common.observer.ObservableValue;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URLDecoder;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Throwables.getRootCause;
import static java.lang.Math.toIntExact;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.security.Bindings.ApiName;
import static net.yudichev.jiotty.security.Bindings.ClientID;
import static net.yudichev.jiotty.security.Bindings.ClientSecret;
import static net.yudichev.jiotty.security.Bindings.Dependency;
import static net.yudichev.jiotty.security.Bindings.LoginPending;
import static net.yudichev.jiotty.security.Bindings.RevocationUrl;
import static net.yudichev.jiotty.security.Bindings.Scope;
import static net.yudichev.jiotty.security.Bindings.TokenUrl;

@SuppressWarnings({"FieldAccessNotGuarded", "NonFinalGuard"}) // @GuardedBy("executor") marks executor confinement, which IntelliJ's lock analysis cannot see
public class OAuth2TokenManagerImpl extends BaseLifecycleComponent implements OAuth2TokenManager {
    /// Token-endpoint error codes that report the grant itself as invalid. No refresh can succeed after one of them, and the user has to authorise again.
    /// The set holds these codes:
    /// - `invalid_grant` (RFC 6749 §5.2), for an expired, revoked or already-consumed grant, which is what a password change produces;
    /// - the OpenID Connect §3.1.2.6 codes that mean the end user must interact.
    ///
    /// The codes that name a client or deployment fault are absent from the set: `invalid_client`, `unauthorized_client`, `invalid_scope`,
    /// `unsupported_grant_type` and `invalid_request`. A stored credential may be perfectly good when such a fault occurs. Dropping the credential would
    /// make every user of a misconfigured client re-authenticate.
    static final ImmutableSet<String> CREDENTIAL_DEAD_ERRORS =
            ImmutableSet.of("invalid_grant", "login_required", "consent_required", "interaction_required", "account_selection_required");
    // Backoff schedule for retrying a failed token request before escalating to PermanentFailure.
    @VisibleForTesting
    static final Duration TOKEN_RETRY_INITIAL_INTERVAL = Duration.ofSeconds(5);
    @VisibleForTesting
    static final Duration TOKEN_RETRY_MAX_ELAPSED_TIME = Duration.ofMinutes(10);
    /// RFC 6749's name for a refresh token, used as a grant type, a request parameter and an RFC 7009 token type hint.
    static final String REFRESH_TOKEN = "refresh_token";
    /// The routine statuses of the token and revocation requests. An authorisation server responds with a 400 when one user's grant has expired or been
    /// revoked.
    static final RoutineHttpStatuses ROUTINE_STATUSES = RoutineHttpStatuses.of(BAD_REQUEST_400);
    private static final Duration TOKEN_RETRY_MAX_INTERVAL = Duration.ofMinutes(1);
    private static final Pattern API_NAME_PATTERN = Pattern.compile("[A-Z][A-Za-z0-9]*");

    protected final Logger logger = LogManager.getLogger(getClass());

    protected final String clientId;
    /// Identifies the API in this manager's log lines, and keys the manager's persisted token. A changed value points the manager at a different key. Every
    /// token stored under the old key is then orphaned, and unrecoverable, because the stored value is sealed with the old key in the AAD. For a
    /// per-instance discriminator such as a user id, use [OAuth2TokenManagerModule.Builder#withLogSubjectId], which puts the id in the executor thread name.
    ///
    /// The {@value HttpClientFactory#SERVICE_TAG} tag of this manager's HTTP client metrics is this name in snake case followed by `_oauth2`. A changed value
    /// starts new series of those metrics.
    protected final String apiName;
    protected final String scope;
    private final Provider<SchedulingExecutor> executorProvider;
    private final VarStore varStore;
    private final Optional<String> clientSecret;
    private final CurrentDateTimeProvider currentDateTimeProvider;
    /// The authentication state. The field holds the latest value and hands the value to each subscriber on subscription, so a subscriber that attaches
    /// after this component has started learns the state published during [#doStart]. [#publishAuthState] and [#subscribeToAccessTokenState] dispatch onto
    /// [#executor], so the field can hold the single-threaded implementation.
    @GuardedBy("executor")
    private final ObservableValue<AuthState> authState = ObservableValue.simple(new AuthState.TransientFailure("Initialising"));
    private final String varStoreKey;
    private final String tokenUrl;
    /// The authorisation server's revocation endpoint, or `null` when none is configured, in which case [#revoke()] only deletes the stored token.
    private final @Nullable String revocationUrl;
    /// Whether a call of [#onNewAuthCode] follows this manager's start. A start with no stored token is then the beginning of a login, and the manager is
    /// not dormant (see [#obtainAccessToken]).
    private final boolean loginPending;
    private final HttpClientFactory httpClientFactory;

    protected SchedulingExecutor executor;
    private OkHttpClient httpClient;
    /// Sends [#revoke()]'s requests to [#revocationUrl]; `null` when none is configured.
    private @Nullable GrantRevocation grantRevocation;
    /// The token last published in an [AuthState.Success], or `null` before the first token and after [#invalidateCredential].
    private @Nullable OauthAccessToken currentToken;
    /// Backoff governing token-request retries, armed on the first failure of a streak and consulted on each subsequent failure.
    @GuardedBy("executor")
    private BackOff tokenRequestBackOff;
    /// Whether a token-request retry streak is in progress, so the first failure of a streak arms [#tokenRequestBackOff] and a success ends it.
    @GuardedBy("executor")
    private boolean retryingTokenRequest;
    /// The pending scheduled token request — a retry ([#retryTokenRequestOrGiveUp]) or a routine refresh ([#scheduleTokenRefresh]) — or `null` when none is
    /// scheduled. Retained so it is cancelled before the next one is scheduled (at most one is ever pending) and by [#invalidateCredential], which must stop a
    /// pending retry/refresh from resurrecting a dropped credential.
    @GuardedBy("executor")
    private @Nullable Closeable pendingScheduledTokenRequest;
    /// Set by [#revoke()]; afterwards no token request is sent and no token response is stored.
    @GuardedBy("executor")
    private boolean revoked;
    /// Whether a token request has been sent and its answer not yet handled.
    @GuardedBy("executor")
    private boolean tokenRequestInFlight;
    /// The refresh token the request in flight when [#revoke()] ran brings back, or `null` when no revocation waits on one. It completes with `null` when that
    /// request returns no refresh token.
    @GuardedBy("executor")
    private @Nullable CompletableFuture<@Nullable String> inFlightRefreshToken;

    @Inject
    public OAuth2TokenManagerImpl(@Dependency Provider<SchedulingExecutor> executorProvider,
                                  CurrentDateTimeProvider currentDateTimeProvider,
                                  @Dependency VarStore varStore,
                                  @ClientID String clientId,
                                  @ClientSecret Optional<String> clientSecret,
                                  @ApiName String apiName,
                                  @TokenUrl String tokenUrl,
                                  @RevocationUrl Optional<String> revocationUrl,
                                  @Scope String scope,
                                  @LoginPending boolean loginPending,
                                  HttpClientFactory httpClientFactory) {
        this.clientId = checkNotNull(clientId);
        this.clientSecret = checkNotNull(clientSecret);
        this.executorProvider = checkNotNull(executorProvider);
        this.currentDateTimeProvider = checkNotNull(currentDateTimeProvider);
        this.varStore = checkNotNull(varStore);
        this.apiName = checkApiName(apiName);
        this.scope = checkNotNull(scope);
        this.tokenUrl = checkNotNull(tokenUrl);
        this.revocationUrl = checkNotNull(revocationUrl).orElse(null);
        this.loginPending = loginPending;
        this.httpClientFactory = checkNotNull(httpClientFactory);
        varStoreKey = varStoreKey(apiName, clientId, scope);
    }

    @Override
    protected void doStart() {
        httpClient = createHttpClient();
        executor = executorProvider.get();
        tokenRequestBackOff = createRetryBackOff();
        if (revocationUrl != null) {
            grantRevocation = new GrantRevocation(apiName,
                                                  new GrantRevocation.Method.Rfc7009(revocationUrl),
                                                  httpClient,
                                                  executor,
                                                  // A revocation answer arriving once this manager has stopped is dropped, as a token response is.
                                                  outcome -> executor.tryExecute("revocationOutcome", () -> ifNotStopped(outcome)),
                                                  this::createRetryBackOff);
        }
        varStore.readValueEncrypted(OauthAccessToken.class, varStoreKey)
                .ifPresentOrElse(accessToken -> {
                                     if (isExpired(accessToken)) {
                                         executor.execute("refreshStoredToken", () -> refreshAccessToken(accessToken.refreshToken()));
                                     } else {
                                         executor.execute("useStoredToken", () -> {
                                             setCurrentToken(accessToken);
                                             scheduleTokenRefresh(accessToken);
                                         });
                                     }
                                 },
                                 this::obtainAccessToken);
    }

    @Override
    protected void doStop() {
        // Tasks on the executor set and clear pendingScheduledTokenRequest, so the cancellation is a task on the executor too. A retry or refresh can fire
        // before the cancellation has run. The retry or refresh then calls the shut-down client, and ifNotStopped drops the outcome of that call.
        executor.executeClose("cancelPendingTokenRequest", logger, () -> pendingScheduledTokenRequest);
        Closeable.closeSafelyIfNotNull(logger, () -> shutdown(httpClient));
    }

    /// Checks that `apiName` is in upper camel case and contains only ASCII letters and digits, as [#httpClientServiceName] requires.
    ///
    /// @return the given API name
    /// @throws IllegalArgumentException if `apiName` does not meet these conditions
    static String checkApiName(String apiName) {
        checkArgument(API_NAME_PATTERN.matcher(apiName).matches(),
                      "the API name must be in upper camel case and contain only ASCII letters and digits, but is '%s'",
                      apiName);
        return apiName;
    }

    /// The var-store key a manager for this API, client and scope keeps its token under, which [StoredGrantRevokerImpl] reads the token back from.
    static String varStoreKey(String apiName, String clientId, String scope) {
        return varStoreKeyPrefix(apiName) + clientId + varStoreKeySuffix(scope);
    }

    /// The start of the var-store key of every token kept for this API, whatever its client and scope.
    static String varStoreKeyPrefix(String apiName) {
        return apiName + "Oauth2Token_";
    }

    /// The end of the var-store key of every token kept for this scope, whatever its API and client.
    static String varStoreKeySuffix(String scope) {
        return "_" + scope;
    }

    /// The form of a refresh-token grant request (RFC 6749 §6), carrying `clientSecret` when the client is a confidential one.
    static RequestBody refreshTokenGrant(String refreshToken, String clientId, Optional<String> clientSecret) {
        var formBuilder = new FormBody.Builder()
                .add("grant_type", REFRESH_TOKEN)
                .add(REFRESH_TOKEN, refreshToken)
                .add("client_id", clientId);
        clientSecret.ifPresent(secret -> formBuilder.add("client_secret", secret));
        return formBuilder.build();
    }

    /// The backoff for retrying a failed request to the authorisation server, giving up once `maxElapsedTime` has passed.
    static BackOff retryBackOff(CurrentDateTimeProvider currentDateTimeProvider, Duration maxElapsedTime) {
        // The backoff reads elapsed time through the injected clock (so tests drive it deterministically via ProgrammableClock), not the wall clock.
        return new ExponentialBackOff.Builder()
                .setInitialIntervalMillis(toIntExact(TOKEN_RETRY_INITIAL_INTERVAL.toMillis()))
                .setMaxIntervalMillis(toIntExact(TOKEN_RETRY_MAX_INTERVAL.toMillis()))
                .setMaxElapsedTimeMillis(toIntExact(maxElapsedTime.toMillis()))
                .setNanoClock(currentDateTimeProvider)
                .build();
    }

    /// Handles a start with no usable stored token:
    /// - With no login pending, the manager stays dormant until a call of [#onNewAuthCode] supplies an auth code. The manager publishes
    ///   [AuthState.PermanentFailure], which means that the user has to re-authorise.
    /// - With a login pending, a call of [#onNewAuthCode] follows the start. The exchange then settles the state to [AuthState.Success] or a failure,
    ///   and until then the state stays an [AuthState.TransientFailure]. An [AuthState.PermanentFailure] would report the just-entered credentials as
    ///   rejected before the exchange completes.
    ///
    /// Subclasses that obtain a token by themselves override this.
    protected void obtainAccessToken() {
        if (loginPending) {
            logger.info("[{}] No valid access token, login pending", apiName);
            publishAuthState(new AuthState.TransientFailure("awaiting login"));
        } else {
            logger.info("[{}] No valid access token, awaiting login authCode ", apiName);
            publishAuthState(new AuthState.PermanentFailure("not authenticated"));
        }
    }

    /// Creates the HTTP client that sends the token and revocation requests. Overridden in tests to inject a deterministic fake.
    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(httpClientServiceName(apiName));
    }

    /// @param apiName an API name that [#checkApiName] accepts
    /// @return the [HttpClientFactory] service name of the OAuth 2 HTTP clients for the API `apiName`: `apiName` in snake case followed by `_oauth2`, such as
    ///         `google_calendar_oauth2` for `GoogleCalendar`
    static String httpClientServiceName(String apiName) {
        return CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, apiName) + "_oauth2";
    }

    @Override
    public Optional<String> clientSecret() {
        return clientSecret;
    }

    @Override
    public String clientId() {
        return clientId;
    }

    @Override
    public String scope() {
        return scope;
    }

    @SuppressWarnings("TypeMayBeWeakened")
    private boolean isExpired(OauthAccessToken accessToken) {
        return currentDateTimeProvider.currentInstant().isAfter(accessToken.expiryTime());
    }

    @Override
    public Closeable subscribeToAccessTokenState(Consumer<? super AuthState> handler) {
        return whenStartedAndNotLifecycling(() -> authState.subscribe(executor, handler));
    }

    /// Publishes `newAuthState` on [#executor], which owns [#authState]. Callers already running there get the same ordering as any other work they queue,
    /// and [#doStart] — which runs on the starting thread — reaches it safely.
    private void publishAuthState(AuthState newAuthState) {
        executor.execute("publishAuthState", () -> authState.accept(newAuthState));
    }

    /// @param query must consist of one or more `name=value` pairs, separated by `&`
    /// @return a map with one entry per distinct parameter name in `query`, in the order in which the names first appear:
    /// - the key is the URL-decoded name of the parameter;
    /// - the value is the URL-decoded value of the last parameter with that name.
    public static Map<String, String> splitQuery(String query) {
        var queryValuesByKey = new LinkedHashMap<String, String>();
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            queryValuesByKey.put(URLDecoder.decode(pair.substring(0, idx), US_ASCII),
                                 URLDecoder.decode(pair.substring(idx + 1), US_ASCII));
        }
        return queryValuesByKey;
    }

    @Override
    public void onNewAuthCode(String authCode, String redirectUri, Optional<String> codeVerifier) {
        logger.info("[{}] auth code received, PKCE code verifier present: {}", apiName, codeVerifier.isPresent());
        var formBuilder = new FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", authCode)
                .add("redirect_uri", redirectUri)
                .add("client_id", clientId);
        clientSecret.ifPresent(secret -> formBuilder.add("client_secret", secret));
        codeVerifier.ifPresent(verifier -> formBuilder.add("code_verifier", verifier));
        RequestBody formBody = formBuilder.build();
        if (!executor.tryExecute("exchangeAuthCode", () -> requestToken(formBody, null))) {
            logger.info("[{}] auth code dropped: the manager has stopped", apiName);
        }
    }

    @Override
    public void invalidate(String rejectedAccessToken, String reason) {
        whenStartedAndNotLifecycling(() -> executor.execute("invalidateCredential", () -> {
            // Honour the rejection only for the token that the caller used, and only while that token is current. A mismatch means that the exchange is
            // still in flight with no token yet, or that a refresh has replaced the rejected token. The rejection is then stale and must not drop the live
            // token. Never log the token itself.
            if (currentToken == null || !currentToken.accessToken().equals(rejectedAccessToken)) {
                logger.info("[{}] ignoring stale credential invalidation: {}", apiName, reason);
                return;
            }
            logger.info("[{}] credential invalidated by caller: {}", apiName, reason);
            invalidateCredential(reason);
        }));
    }

    @Override
    public CompletableFuture<Void> revoke() {
        return executeWhileStarted(() -> executor.submit(this::dropCredentialForRevocation)
                                                 .thenCompose(dropped -> requestRevocation(dropped.storedRefreshToken())
                                                         .thenCombine(dropped.inFlightRefreshToken().thenCompose(this::requestRevocation), (_, _) -> null)));
    }

    /// Ends this manager's use of its credential: deletes the stored token through [#invalidateCredential], and arranges for the grant a token request still
    /// in flight brings back to be revoked too. Runs on [#executor].
    private DroppedCredential dropCredentialForRevocation() {
        revoked = true;
        CompletableFuture<@Nullable String> refreshTokenInFlight = tokenRequestInFlight ? new CompletableFuture<>() : completedFuture(null);
        inFlightRefreshToken = tokenRequestInFlight ? refreshTokenInFlight : null;
        String storedRefreshToken;
        try {
            storedRefreshToken = varStore.readValueEncrypted(OauthAccessToken.class, varStoreKey).map(OauthAccessToken::refreshToken).orElse(null);
        } finally {
            invalidateCredential("revoked");
        }
        logger.info("[{}] stored token deleted for revocation", apiName);
        return new DroppedCredential(storedRefreshToken, refreshTokenInFlight);
    }

    /// Asks the authorisation server to revoke the grant behind `refreshToken`, retrying a transient failure until the retry budget is spent.
    ///
    /// @param refreshToken the refresh token to revoke, or `null` when there is none, in which case nothing is sent
    /// @return completes once the grant has ended; fails when the authorisation server refused or could not be reached
    private CompletableFuture<Void> requestRevocation(@Nullable String refreshToken) {
        return refreshToken == null || grantRevocation == null
               ? completedFuture(null)
               : grantRevocation.revoke(refreshToken).thenAccept(result -> {
                   if (result != StoredGrantRevoker.Result.ENDED) {
                       throw new RuntimeException(apiName + ": the authorisation server did not end the grant: " + result);
                   }
               });
    }

    private BackOff createRetryBackOff() {
        return retryBackOff(currentDateTimeProvider, TOKEN_RETRY_MAX_ELAPSED_TIME);
    }

    private void refreshAccessToken(String refreshToken) {
        requestToken(refreshTokenGrant(refreshToken, clientId, clientSecret), refreshToken);
    }

    /// Sends a token request and handles its answer on [#executor]. Runs on [#executor].
    private void requestToken(RequestBody formBody, @Nullable String fallbackRefreshToken) {
        if (revoked) {
            logger.info("[{}] token request not sent: the credential is revoked", apiName);
            return;
        }
        tokenRequestInFlight = true;
        logger.info("[{}] requesting token", apiName);
        Request request = new Request.Builder().url(tokenUrl).tag(RoutineHttpStatuses.class, ROUTINE_STATUSES).post(formBody).build();
        Instant requestTime = currentDateTimeProvider.currentInstant();

        var future = new CompletableFuture<Either<OauthAccessTokenResponse, OauthErrorResponse>>();
        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                future.completeExceptionally(e);
            }

            @Override
            public void onResponse(Call call, Response response) {
                try (ResponseBody body = response.body()) {
                    String bodyString = checkNotNull(body).string();
                    if (response.isSuccessful()) {
                        future.complete(Either.left(parseTokenEndpointAnswer(bodyString, OauthAccessTokenResponse.class, response.code())));
                    } else {
                        future.complete(Either.right(parseTokenEndpointAnswer(bodyString, OauthErrorResponse.class, response.code())));
                    }
                } catch (RuntimeException | IOException e) {
                    future.completeExceptionally(new RuntimeException("Failed to process token response", e));
                }
            }
        });

        // If the component stopped while the request was in flight, the orphaned response is dropped instead of being rejected by the dead executor.
        future.whenComplete((responseEither, throwable) -> executor.tryExecute(
                "tokenResponse",
                () -> ifNotStopped(() -> handleTokenResponse(requestTime, formBody, fallbackRefreshToken, responseEither, throwable))));
    }

    /// @param <T> the type of the parsed answer
    /// @throws RuntimeException if `body` cannot be parsed. The message contains the HTTP status and the type of the parser's root exception, and must not
    ///                          contain the parser's own message, which can quote the tokens in `body`.
    private static <T> T parseTokenEndpointAnswer(String body, Class<T> type, int status) {
        try {
            return Json.parse(body, type);
        } catch (RuntimeException e) {
            throw new RuntimeException("unreadable token endpoint answer (HTTP " + status + "): " + getRootCause(e).getClass().getSimpleName());
        }
    }

    /// Handles a completed token request on [#executor]:
    /// - a successful response goes to [#handleSuccessResponse];
    /// - an OAuth error goes to [#handleErrorResponse];
    /// - a transport error, or an exception thrown while processing the response, goes to [#retryTokenRequestOrGiveUp].
    ///
    /// @param responseEither the parsed token response, or `null` when the request failed in transport (then `throwable` is set)
    /// @param throwable      the transport failure, or `null` when the request produced a `responseEither`
    private void handleTokenResponse(Instant requestTime,
                                     RequestBody formBody,
                                     @Nullable String fallbackRefreshToken,
                                     @Nullable Either<OauthAccessTokenResponse, OauthErrorResponse> responseEither,
                                     @Nullable Throwable throwable) {
        tokenRequestInFlight = false;
        if (revoked) {
            logger.info("[{}] token response not stored: the credential is revoked", apiName);
            if (inFlightRefreshToken != null) {
                inFlightRefreshToken.complete(responseEither == null
                                              ? null
                                              : responseEither.getLeft().flatMap(OauthAccessTokenResponse::refreshToken).orElse(null));
                inFlightRefreshToken = null;
            }
            return;
        }
        Throwable failure = throwable;
        if (failure == null) {
            try {
                assert responseEither != null;
                responseEither.accept(successResponse -> handleSuccessResponse(requestTime, successResponse, fallbackRefreshToken),
                                      errorResponse -> handleErrorResponse(formBody, fallbackRefreshToken, errorResponse));
                return;
            } catch (RuntimeException e) {
                failure = e;
            }
        }
        logger.info("[{}] failed to obtain token", apiName, failure);
        retryTokenRequestOrGiveUp(formBody, fallbackRefreshToken, humanReadableMessage(failure));
    }

    private void handleSuccessResponse(Instant requestTime, OauthAccessTokenResponse response, @Nullable String fallbackRefreshToken) {
        logger.info("[{}] token received", apiName);
        validateTokenType(response);
        OauthAccessToken token = responseToToken(requestTime, response, fallbackRefreshToken);
        varStore.saveValueEncrypted(varStoreKey, token);
        setCurrentToken(token);
        retryingTokenRequest = false;
        scheduleTokenRefresh(token);
    }

    /// Reschedules a failed token request after a backoff delay, or — once [#tokenRequestBackOff]'s maximum elapsed time is reached — gives up and escalates to
    /// [AuthState.PermanentFailure]. This is the only path that re-drives a request after a failure ([#scheduleTokenRefresh] schedules the routine refresh
    /// solely on success), so a token-endpoint failure keeps being retried here until it recovers or is escalated. The backoff is armed on the first failure of
    /// a streak; a later success ([#handleSuccessResponse]) ends the streak.
    ///
    /// @param fallbackRefreshToken the refresh token re-sent on each retry, or `null` when retrying an initial authorization-code exchange (which carries no
    /// prior refresh token)
    private void retryTokenRequestOrGiveUp(RequestBody formBody, @Nullable String fallbackRefreshToken, String description) {
        if (!retryingTokenRequest) {
            retryingTokenRequest = true;
            tokenRequestBackOff.reset();
        }
        long backOffMillis = tokenRequestBackOff.nextBackOffMillis();
        if (backOffMillis == BackOff.STOP) {
            retryingTokenRequest = false;
            logger.info("[{}] giving up obtaining token after retrying for {}ms: {}", apiName, tokenRequestBackOff.getMaxElapsedTimeMillis(), description);
            publishAuthState(new AuthState.PermanentFailure(description));
        } else {
            logger.info("[{}] token request failed ({}); retrying in {}ms", apiName, description, backOffMillis);
            publishAuthState(new AuthState.TransientFailure(description));
            scheduleTokenRequest(Duration.ofMillis(backOffMillis), () -> requestToken(formBody, fallbackRefreshToken));
        }
    }

    private void validateTokenType(OauthAccessTokenResponse response) {
        String tokenType = response.tokenType()
                                   .orElseThrow(() -> new RuntimeException(apiName + ": token response missing required 'token_type' field"));
        if (!"bearer".equals(tokenType.toLowerCase(Locale.ROOT))) {
            throw new RuntimeException(apiName + ": unsupported token type '" + tokenType + "', only 'Bearer' is supported");
        }
    }

    /// Handles an [OauthErrorResponse] on [#executor]:
    /// - a [#CREDENTIAL_DEAD_ERRORS] code means the credential itself is dead, and the credential is dropped immediately;
    /// - every other error, such as `temporarily_unavailable` or a client misconfiguration such as `invalid_client`, is treated like a transport failure.
    ///   The request is retried with backoff and escalated to [AuthState.PermanentFailure] once the retry budget is exhausted.
    ///
    /// A token-endpoint error therefore never leaves the manager dormant with no token, no pending request and no user-visible state.
    ///
    /// @param fallbackRefreshToken the refresh token re-sent on each retry; `null` when the failed request was an initial authorisation-code exchange,
    ///                             which carries no prior refresh token
    private void handleErrorResponse(RequestBody formBody, @Nullable String fallbackRefreshToken, OauthErrorResponse errorResponse) {
        String description = errorResponse.errorDescription().orElse(errorResponse.error());
        logger.info("[{}] token request failed: {} ({})", apiName, errorResponse.error(), description);
        if (CREDENTIAL_DEAD_ERRORS.contains(errorResponse.error())) {
            invalidateCredential(description);
        } else {
            retryTokenRequestOrGiveUp(formBody, fallbackRefreshToken, description);
        }
    }

    /// Marks the credential permanently unusable on [#executor], in these steps:
    /// 1. cancels any pending scheduled retry or refresh, and ends the retry streak;
    /// 2. drops the token in memory and in the [VarStore], so that no scheduled request resurrects the dead credential and a later re-authentication starts
    ///    clean;
    /// 3. escalates to [AuthState.PermanentFailure].
    private void invalidateCredential(String reason) {
        cancelPendingTokenRequest();
        retryingTokenRequest = false;
        currentToken = null;
        varStore.clearValue(varStoreKey);
        publishAuthState(new AuthState.PermanentFailure(reason));
    }

    private OauthAccessToken responseToToken(Instant currentTime, OauthAccessTokenResponse response, @Nullable String fallbackRefreshToken) {
        String refreshToken = response.refreshToken().orElse(fallbackRefreshToken);
        if (refreshToken == null) {
            throw new RuntimeException(apiName + ": token response missing 'refresh_token' and no existing refresh token available");
        }

        Instant expiryTime = currentTime.plusSeconds(response.expiresInSec());
        Instant refreshTime = currentTime.plusSeconds((long) response.expiresInSec() * 8 / 10);
        Duration bufferBeforeExpiry = Duration.between(refreshTime, expiryTime);
        if (bufferBeforeExpiry.compareTo(Duration.ofMinutes(1)) < 0) {
            throw new RuntimeException(apiName + ": OAuth2 response token's 'expires_in' value " + response.expiresInSec()
                                       + " is too small: the resulting token refresh time " + refreshTime + " is too close to expiry time " + expiryTime);
        }
        return OauthAccessToken.of(response.accessToken(), refreshToken, refreshTime);
    }

    protected void setCurrentToken(OauthAccessToken accessToken) {
        logger.debug("[{}] token set, expires at {}", apiName, accessToken.expiryTime());
        currentToken = accessToken;
        publishAuthState(new AuthState.Success(accessToken.accessToken()));
    }

    private void scheduleTokenRefresh(OauthAccessToken token) {
        Duration expiryDelay = Duration.between(currentDateTimeProvider.currentInstant(), token.expiryTime());
        logger.info("[{}] will refresh token in {} ({})", apiName, expiryDelay, token.expiryTime());
        String refreshToken = token.refreshToken();
        scheduleTokenRequest(expiryDelay, () -> refreshAccessToken(refreshToken));
    }

    /// Schedules `command` after `delay` as the single pending token request, cancelling any previously-scheduled retry/refresh first — so at most one is ever
    /// pending and [#invalidateCredential] can stop it. Runs on [#executor].
    private void scheduleTokenRequest(Duration delay, Runnable command) {
        cancelPendingTokenRequest();
        pendingScheduledTokenRequest = executor.schedule(delay, command);
    }

    private void cancelPendingTokenRequest() {
        Closeable.closeSafelyIfNotNull(logger, pendingScheduledTokenRequest);
        pendingScheduledTokenRequest = null;
    }

    /// What [#revoke()] has left to revoke once the stored token is deleted.
    ///
    /// @param storedRefreshToken   the refresh token the deleted token carried, or `null` when no token was stored
    /// @param inFlightRefreshToken completes with the refresh token a token request in flight brings back, or with `null` when none is in flight or it brings
    ///                             none back
    private record DroppedCredential(@Nullable String storedRefreshToken, CompletableFuture<@Nullable String> inFlightRefreshToken) {
        private DroppedCredential {
            checkNotNull(inFlightRefreshToken);
        }
    }
}
