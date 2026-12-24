package net.yudichev.jiotty.user.ui;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.yudichev.jiotty.adminalerts.AdminAlertService;
import net.yudichev.jiotty.adminalerts.AdminAlertSeverity;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.MutableReference;
import net.yudichev.jiotty.user.persistence.UserProfile;
import net.yudichev.jiotty.user.ui.io.testing.FakeAsyncContext;
import net.yudichev.jiotty.user.ui.sse.testing.CapturingServletOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static net.yudichev.jiotty.common.metrics.PrometheusRegistries.createPrometheusRegistry;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.CONFLICT_409;
import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.user.ui.AuthenticatedUIRequestAuthoriser.OUTCOME_AUTHENTICATED;
import static net.yudichev.jiotty.user.ui.AuthenticatedUIRequestAuthoriser.OUTCOME_MISSING_TOKEN;
import static net.yudichev.jiotty.user.ui.AuthenticatedUIRequestAuthoriser.OUTCOME_REJECTED;
import static net.yudichev.jiotty.user.ui.PreAuthAdmissionControl.Outcome.ADMITTED;
import static net.yudichev.jiotty.user.ui.PreAuthAdmissionControl.Outcome.VERIFY_SATURATED;
import static net.yudichev.jiotty.user.ui.UserTokenAuthoriser.TokenNotAuthenticated.Reason;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthenticatedUIRequestAuthoriserTest {
    private static final String TOKEN = "token-1";
    private static final String BEARER_HEADER = BEARER_PREFIX + TOKEN;
    private static final UserProfile PROFILE = new UserProfile("user-1",
                                                               "user@example.com",
                                                               Optional.of("Alex"),
                                                               ZoneId.of("Europe/London"),
                                                               Instant.parse("2026-03-13T12:00:00Z"),
                                                               Instant.parse("2026-03-13T12:00:00Z"));

    @Mock
    private UserTokenAuthoriser userTokenAuthoriser;
    @Mock
    private AdminAlertService alertService;
    private AuthenticatedUIRequestAuthoriser authoriser;
    @Mock
    private HttpServletRequest request;
    @Mock
    private HttpServletResponse response;
    @Mock
    private FilterChain chain;
    private FakeAsyncContext asyncContext;
    private CapturingServletOutputStream responseOutput;
    private MeterRegistry meterRegistry;
    private ProgrammableClock clock;
    private PerUidRateLimiter perUidRateLimiter;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        clock = new ProgrammableClock();
        clock.setTime(Instant.parse("2026-07-20T12:00:00Z"));
        // Generous limits so the existing cases exercise the authenticated path; the admission cases below tighten them.
        perUidRateLimiter = perUidLimiterWith(1000.0);
        var admissionControl = new PreAuthAdmissionControl(clock, 1000.0, 1000, false, meterRegistry);
        authoriser = new AuthenticatedUIRequestAuthoriser(userTokenAuthoriser, admissionControl, perUidRateLimiter, alertService, meterRegistry);
        asyncContext = new FakeAsyncContext(request, response);
        lenient().when(request.startAsync()).thenReturn(asyncContext);
    }

    /// A source past its rate is refused before the request goes async, so it never reaches token verification.
    @Test
    void rejectsWithTooManyRequestsOncePastTheRate() throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1.0, 10);
        prepareResponseOutput();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        when(request.getRemoteAddr()).thenReturn("10.0.0.1");
        control.tryAdmit(request);   // spends this source's allowance

        authoriser.authorise(request, response, chain);

        verify(response).setStatus(TOO_MANY_REQUESTS_429);
        verify(request, never()).startAsync();
        verify(userTokenAuthoriser, never()).deliverTokenStateTo(anyString(), any());
        assertThat(responseOutput.output()).contains(AuthenticatedUIRequestAuthoriser.PRE_AUTH_RATE_LIMITED_MESSAGE);
    }

    /// With every verification slot taken, a further caller is shed rather than queued behind them.
    @Test
    void rejectsWithServiceUnavailableWhenVerificationSlotsAreExhausted() throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        prepareResponseOutput();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        when(request.getRemoteAddr()).thenReturn("10.0.0.1");
        control.tryAdmit(request);   // takes the only verification slot

        authoriser.authorise(request, response, chain);

        verify(response).setStatus(SERVICE_UNAVAILABLE_503);
        verify(request, never()).startAsync();
        verify(userTokenAuthoriser, never()).deliverTokenStateTo(anyString(), any());
    }

    /// An authenticated user past its per-user API rate is shed with 429 after verification, before its request is dispatched onward — and its verification
    /// slot still returns. The user's identity is known only after verification, so this limit runs on the async body, unlike the per-source one up front.
    @Test
    void rejectsWithTooManyRequestsWhenTheUserIsPastItsApiRate(@Mock HttpServletRequest laterRequest) throws Exception {
        var perUid = perUidLimiterWith(1.0);
        var control = new PreAuthAdmissionControl(clock, 1000.0, 1, false, meterRegistry);
        authoriser = new AuthenticatedUIRequestAuthoriser(userTokenAuthoriser, control, perUid, alertService, meterRegistry);
        perUid.tryAdmit(PROFILE.id());   // spends this user's allowance
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        prepareResponseOutput();
        deliverTokenState(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.empty()));

        authoriser.authorise(request, response, chain);

        verify(response).setStatus(TOO_MANY_REQUESTS_429);
        assertThat(asyncContext.completions()).isEqualTo(1);
        assertThat(asyncContext.dispatches()).isZero();
        assertThat(responseOutput.output()).contains(AuthenticatedUIRequestAuthoriser.PER_UID_RATE_LIMITED_MESSAGE);
        assertThat(control.tryAdmit(laterRequest)).as("the verification slot returns even though the user was rate-limited").isEqualTo(ADMITTED);
    }

    /// However the request's exchange ends without the request's token state, the admitted request's verification slot goes back to the pool. A slot that
    /// leaked on any of these paths would be lost for the life of the process, and the pool would shrink for good.
    @ParameterizedTest
    @MethodSource
    void returnsTheVerificationSlotWhenTheExchangeEnds(String endingName, Consumer<FakeAsyncContext> ending, @Mock HttpServletRequest laterRequest)
            throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);

        authoriser.authorise(request, response, chain);   // admitted, holding the only slot

        assertThat(control.tryAdmit(laterRequest)).as("%s: slot still held while verification is outstanding", endingName).isEqualTo(VERIFY_SATURATED);

        ending.accept(asyncContext);

        assertThat(control.tryAdmit(laterRequest)).as("%s: slot returned", endingName).isEqualTo(ADMITTED);
    }

    static Stream<Arguments> returnsTheVerificationSlotWhenTheExchangeEnds() {
        return Stream.of(arguments("completion", (Consumer<FakeAsyncContext>) FakeAsyncContext::complete),
                         arguments("abort", (Consumer<FakeAsyncContext>) FakeAsyncContext::abort));
    }

    /// The token state's callback and the exchange's end both release the slot. A release on each path would return permits that the request never took.
    /// The pool would then grow past its bound, and the occupancy gauge would go negative.
    @Test
    void returnsTheVerificationSlotAtMostOnce(@Mock HttpServletRequest laterRequest) throws Exception {
        // Its own registry: a gauge name registered by the fixture's control would otherwise win, and this case asserts on occupancy.
        var ownRegistry = new SimpleMeterRegistry();
        var control = new PreAuthAdmissionControl(clock, 1000.0, 1, false, ownRegistry);
        authoriser = new AuthenticatedUIRequestAuthoriser(userTokenAuthoriser, control, perUidRateLimiter, alertService, ownRegistry);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        prepareResponseOutput();
        deliverTokenState(new UserTokenAuthoriser.TokenNotAuthenticated(Reason.INVALID, "expired"));

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.isContainerCompleted()).as("the exchange has ended, which releases the slot a second time").isTrue();
        assertThat(control.tryAdmit(laterRequest)).as("the one returned slot is reusable").isEqualTo(ADMITTED);
        assertThat(control.tryAdmit(laterRequest)).as("but only one slot ever existed").isEqualTo(VERIFY_SATURATED);
        assertThat(ownRegistry.get(PreAuthAdmissionControl.INFLIGHT_GAUGE).gauge().value())
                .as("occupancy stays at the one live admission rather than going negative")
                .isEqualTo(1.0);
    }

    /// The slot bounds verification, not the request. A handler may hold the request open for hours, as an SSE stream does. A request that held the slot
    /// for that whole time would exhaust the pool after a handful of streams.
    @Test
    void returnsTheVerificationSlotOnceTheTokenStateIsActedOn(@Mock HttpServletRequest laterRequest) throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        deliverTokenState(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.empty()));

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.dispatches()).isEqualTo(1);
        assertThat(control.tryAdmit(laterRequest)).as("the slot is free once the token has been verified and dispatched onward").isEqualTo(ADMITTED);
    }

    /// An authorisation body that throws is answered 503 and completes its exchange, returning the verification slot.
    @Test
    void returnsTheVerificationSlotWhenTheAuthorisationBodyThrows(@Mock HttpServletRequest laterRequest) throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        prepareResponseOutput();
        // Lenient: the exchange records itself in an attribute of its own first.
        lenient().doThrow(new IllegalStateException("request recycled"))
                 .when(request).setAttribute(eq(UserTokenAuthoriser.CUSTOM_DATA_REQUEST_ATTRIBUTE), any());
        deliverTokenState(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.of(new Object())));

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.completions()).isEqualTo(1);
        verify(response).setStatus(SERVICE_UNAVAILABLE_503);
        assertThat(responseOutput.output()).contains(Reason.TECHNICAL_FAILURE.name()).contains(AuthenticatedUIRequestAuthoriser.AUTHORISATION_FAILED_MESSAGE);
        assertThat(control.tryAdmit(laterRequest)).as("the slot returns after the authorisation body throws").isEqualTo(ADMITTED);
        // A technical authorisation failure locks the user out, so it raises an admin alert.
        verify(alertService).raise(eq(AdminAlertSeverity.ERROR),
                                   eq(AuthenticatedUIRequestAuthoriser.AUTHORISATION_FAILED_ALERT_TITLE),
                                   any(),
                                   any(Throwable.class));
    }

    /// An [Error] means the JVM is in no state to serve this request. The [Error] propagates untouched, and is not reported as a failed authorisation. The
    /// slot comes back to the pool on the way out.
    @Test
    void propagatesAnErrorAndReturnsTheVerificationSlot(@Mock HttpServletRequest laterRequest) {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        var fatal = new StackOverflowError("stack exhausted");
        // Lenient: the exchange records itself in an attribute of its own first.
        lenient().doThrow(fatal).when(request).setAttribute(eq(UserTokenAuthoriser.CUSTOM_DATA_REQUEST_ATTRIBUTE), any());
        deliverTokenState(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.of(new Object())));

        assertThatThrownBy(() -> authoriser.authorise(request, response, chain)).isSameAs(fatal);

        assertThat(asyncContext.completions()).isZero();
        assertThat(control.tryAdmit(laterRequest)).as("the slot returns even though the error was left to propagate").isEqualTo(ADMITTED);
    }

    /// The request has gone async before its token state is asked for, so a failure to ask is answered here: no other code path would ever answer it.
    @Test
    void answersARequestWhoseTokenStateCannotBeAskedFor(@Mock HttpServletRequest laterRequest) throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        prepareResponseOutput();
        doThrow(new IllegalStateException("not started")).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());

        authoriser.authorise(request, response, chain);

        verify(response).setStatus(SERVICE_UNAVAILABLE_503);
        assertThat(asyncContext.completions()).isEqualTo(1);
        assertThat(control.tryAdmit(laterRequest)).isEqualTo(ADMITTED);
        verify(alertService).raise(eq(AdminAlertSeverity.ERROR),
                                   eq(AuthenticatedUIRequestAuthoriser.AUTHORISATION_FAILED_ALERT_TITLE),
                                   any(),
                                   any(Throwable.class));
    }

    /// A token state that never arrives leaves the request to its deadline, which answers it as failed, raises an alert, and returns the slot.
    @Test
    void answersARequestWhoseTokenStateNeverArrivesAtItsDeadline(@Mock HttpServletRequest laterRequest) throws Exception {
        PreAuthAdmissionControl control = admissionControlWith(1000.0, 1);
        arrangeAdmittedRequestAwaitingVerification(laterRequest);
        prepareResponseOutput();
        authoriser.authorise(request, response, chain);
        assertThat(asyncContext.pendingDeadlines()).containsExactly(AuthenticatedUIRequestAuthoriser.AUTHORISATION_DEADLINE);

        asyncContext.expireDeadlines();

        verify(response).setStatus(SERVICE_UNAVAILABLE_503);
        assertThat(asyncContext.completions()).isEqualTo(1);
        assertThat(control.tryAdmit(laterRequest)).isEqualTo(ADMITTED);
        verify(alertService).raise(eq(AdminAlertSeverity.WARNING), eq(AuthenticatedUIRequestAuthoriser.AUTHORISATION_TIMED_OUT_ALERT_TITLE), anyString());
    }

    /// A token state arriving after the deadline has answered the request finds nothing left to act on.
    @Test
    void ignoresATokenStateArrivingAfterTheDeadline() throws Exception {
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        prepareResponseOutput();
        MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>> tokenStateHandler = captureTokenStateHandler();
        authoriser.authorise(request, response, chain);
        asyncContext.expireDeadlines();

        tokenStateHandler.get().accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.empty()));

        assertThat(asyncContext.dispatches()).isZero();
    }

    /// A token state arriving after the request's exchange was aborted is not acted on: the request is not dispatched, and no authorisation is timed.
    @Test
    void ignoresATokenStateArrivingAfterTheExchangeWasAborted() throws IOException {
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>> tokenStateHandler = captureTokenStateHandler();
        authoriser.authorise(request, response, chain);
        asyncContext.abort();

        tokenStateHandler.get().accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.empty()));

        assertThat(asyncContext.dispatches()).isZero();
        assertThat(authoriseTimer(OUTCOME_AUTHENTICATED)).isNotNull().returns(0L, Timer::count);
    }

    /// Anything that is not a non-blank `Bearer <token>` is treated as no token at all, so it is refused before any verification work.
    @ParameterizedTest
    @ValueSource(strings = {"Basic dXNlcjpwYXNz", "Bearer", "Bearer    ", "bearer token-1"})
    @NullSource
    void rejectsMissingBearerToken(String authorizationHeader) throws Exception {
        prepareResponseOutput();
        when(request.getHeader(AUTHORIZATION)).thenReturn(authorizationHeader);

        authoriser.authorise(request, response, chain);

        verify(response).setStatus(UNAUTHORIZED_401);
        verify(userTokenAuthoriser, never()).deliverTokenStateTo(anyString(), any());
        assertThat(responseOutput.output()).contains(Reason.INVALID.name()).contains(AuthenticatedUIRequestAuthoriser.MISSING_TOKEN_MESSAGE);
        assertThat(authoriseTimer(OUTCOME_MISSING_TOKEN))
                .as("ui_authorise_seconds is tagged outcome=missing_token when no bearer token is present")
                .isNotNull()
                .returns(1L, Timer::count);
    }

    @ParameterizedTest
    @ValueSource(strings = {OUTCOME_MISSING_TOKEN, OUTCOME_AUTHENTICATED, OUTCOME_REJECTED})
    void authoriseTimer_publishesHistogramBuckets(String outcome) {
        meterRegistry = createPrometheusRegistry();

        admissionControlWith(1000.0, 1);

        assertThat(authoriseTimer(outcome)).isNotNull()
                                           .satisfies(timer -> assertThat(timer.takeSnapshot().histogramCounts()).isNotEmpty());
    }

    @ParameterizedTest
    @EnumSource(UserTokenAuthoriser.TokenNotAuthenticated.Reason.class)
    void mapsNotAuthenticatedStatesToHttpStatuses(UserTokenAuthoriser.TokenNotAuthenticated.Reason reason) throws Exception {
        prepareResponseOutput();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        doAnswer(invocation -> {
            Consumer<? super UserTokenAuthoriser.TokenState> handler = invocation.getArgument(1);
            handler.accept(new UserTokenAuthoriser.TokenNotAuthenticated(reason, "failure"));
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.getTimeout()).isZero();
        assertThat(asyncContext.completions()).isEqualTo(1);
        verify(response).setStatus(expectedStatus(reason));
        assertThat(responseOutput.output()).contains(reason.name()).contains("failure");
        assertThat(authoriseTimer(OUTCOME_REJECTED))
                .as("ui_authorise_seconds is tagged outcome=rejected when the token is not authenticated")
                .isNotNull()
                .returns(1L, Timer::count);
    }

    @Test
    void createsRequestContextAndProvidesInvalidationSubscription() throws Exception {
        prepareRequestContextAttributes();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        var uiServer = new FakeUIServer();
        var tokenStateSubscriptionHandler = new MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>>();
        doAnswer(invocation -> {
            Consumer<? super UserTokenAuthoriser.TokenState> handler = invocation.getArgument(1);
            handler.accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, uiServer, Optional.empty()));
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());
        when(userTokenAuthoriser.subscribeToTokenState(eq(TOKEN), any())).thenAnswer(invocation -> {
            tokenStateSubscriptionHandler.set(invocation.getArgument(1));
            return Closeable.noop();
        });

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.dispatches()).isEqualTo(1);
        assertThat(RequestContextFilter.requestContext(request).uiServerRuntime()).isSameAs(uiServer);
        assertThat(authoriseTimer(OUTCOME_AUTHENTICATED))
                .as("ui_authorise_seconds is tagged outcome=authenticated on the success path")
                .isNotNull()
                .returns(1L, Timer::count);

        var invalidated = new MutableReference<>(false);
        Closeable subscription = RequestContextFilter.requestContext(request).subscribeToInvalidation(() -> invalidated.set(true));
        tokenStateSubscriptionHandler.get().accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, uiServer, Optional.empty()));
        assertThat(invalidated.get()).isFalse();

        tokenStateSubscriptionHandler.get()
                                     .accept(new UserTokenAuthoriser.TokenNotAuthenticated(UserTokenAuthoriser.TokenNotAuthenticated.Reason.INVALID,
                                                                                           "expired"));
        assertThat(invalidated.get()).isTrue();
        subscription.close();
    }

    @Test
    void invalidatesStreamWhenAuthenticatedStateCarriesDifferentRuntime() throws Exception {
        prepareRequestContextAttributes();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        var boundRuntime = new FakeUIServer();
        var tokenStateSubscriptionHandler = new MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>>();
        doAnswer(invocation -> {
            Consumer<? super UserTokenAuthoriser.TokenState> handler = invocation.getArgument(1);
            handler.accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, boundRuntime, Optional.empty()));
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());
        when(userTokenAuthoriser.subscribeToTokenState(eq(TOKEN), any())).thenAnswer(invocation -> {
            tokenStateSubscriptionHandler.set(invocation.getArgument(1));
            return Closeable.noop();
        });

        authoriser.authorise(request, response, chain);

        var invalidated = new MutableReference<>(false);
        Closeable subscription = RequestContextFilter.requestContext(request).subscribeToInvalidation(() -> invalidated.set(true));

        // a later authenticated state carrying a DIFFERENT runtime supersedes the bound one, so the stream must close
        tokenStateSubscriptionHandler.get().accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.empty()));
        assertThat(invalidated.get()).isTrue();
        subscription.close();
    }

    @Test
    void exposesTokenCustomDataAsRequestAttribute() throws Exception {
        prepareRequestContextAttributes();
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        var customData = new Object();
        doAnswer(invocation -> {
            Consumer<? super UserTokenAuthoriser.TokenState> handler = invocation.getArgument(1);
            handler.accept(new UserTokenAuthoriser.TokenAuthenticated(PROFILE, new FakeUIServer(), Optional.of(customData)));
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());

        authoriser.authorise(request, response, chain);

        assertThat(asyncContext.dispatches()).isEqualTo(1);
        assertThat(request.getAttribute(UserTokenAuthoriser.CUSTOM_DATA_REQUEST_ATTRIBUTE)).isSameAs(customData);
    }

    /// Builds a control with the given limits and rewires the authoriser around it, which every admission case needs before it can arrange anything else.
    private PreAuthAdmissionControl admissionControlWith(double requestsPerSecond, int maxInFlightVerifications) {
        var control = new PreAuthAdmissionControl(clock, requestsPerSecond, maxInFlightVerifications, false, meterRegistry);
        authoriser = new AuthenticatedUIRequestAuthoriser(userTokenAuthoriser, control, perUidRateLimiter, alertService, meterRegistry);
        return control;
    }

    private PerUidRateLimiter perUidLimiterWith(double requestsPerSecond) {
        // Burst equal to the rate keeps these cases simple: spending the rate's worth exhausts the allowance.
        return new PerUidRateLimiter(clock, requestsPerSecond, requestsPerSecond, meterRegistry);
    }

    /// Arranges a request that admission lets through and that then sits awaiting its token state, plus a second source for probing the pool.
    private void arrangeAdmittedRequestAwaitingVerification(HttpServletRequest laterRequest) {
        when(request.getHeader(AUTHORIZATION)).thenReturn(BEARER_HEADER);
        when(request.getRemoteAddr()).thenReturn("10.0.0.1");
        when(laterRequest.getRemoteAddr()).thenReturn("10.0.0.2");
    }

    private void deliverTokenState(UserTokenAuthoriser.TokenState state) {
        doAnswer(invocation -> {
            Consumer<? super UserTokenAuthoriser.TokenState> handler = invocation.getArgument(1);
            handler.accept(state);
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());
    }

    /// Makes [UserTokenAuthoriser#deliverTokenStateTo] hold the handler that it is given, so that the test can invoke the handler later.
    private MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>> captureTokenStateHandler() {
        var tokenStateHandler = new MutableReference<Consumer<? super UserTokenAuthoriser.TokenState>>();
        doAnswer(invocation -> {
            tokenStateHandler.set(invocation.getArgument(1));
            return null;
        }).when(userTokenAuthoriser).deliverTokenStateTo(eq(TOKEN), any());
        return tokenStateHandler;
    }

    private void prepareResponseOutput() throws Exception {
        responseOutput = new CapturingServletOutputStream();
        when(response.getOutputStream()).thenReturn(responseOutput);
    }

    private void prepareRequestContextAttributes() {
        var requestAttributes = new HashMap<String, Object>();
        doAnswer(invocation -> {
            requestAttributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(request).setAttribute(anyString(), any());
        when(request.getAttribute(anyString())).thenAnswer(invocation -> {
            String attrName = invocation.getArgument(0);
            return requestAttributes.get(attrName);
        });
    }

    private @Nullable Timer authoriseTimer(String outcome) {
        return meterRegistry.find(AuthenticatedUIRequestAuthoriser.AUTHORISE_TIMER).tag(AuthenticatedUIRequestAuthoriser.TAG_OUTCOME, outcome).timer();
    }

    private static int expectedStatus(UserTokenAuthoriser.TokenNotAuthenticated.Reason reason) {
        return switch (reason) {
            case INVALID -> UNAUTHORIZED_401;
            case USER_DISABLED, REGISTRATION_REFUSED -> FORBIDDEN_403;
            case EMAIL_ALREADY_REGISTERED -> CONFLICT_409;
            case TECHNICAL_FAILURE -> SERVICE_UNAVAILABLE_503;
        };
    }
}
