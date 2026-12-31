package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import net.yudichev.jiotty.common.rest.OkHttpStubs;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import net.yudichev.jiotty.persistence.varstore.VarStore.UnreadableValueException;
import net.yudichev.jiotty.persistence.varstore.VarStoreTransaction;
import net.yudichev.jiotty.security.StoredGrantRevoker.Result;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.formValuesByFieldName;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.security.GrantRevocation.ROTATIONS;
import static net.yudichev.jiotty.security.GrantRevocation.TOKEN_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.CLIENT_ID_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.CLIENT_SECRET_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.GRANT_TYPE_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.INVALID_GRANT_ERROR;
import static net.yudichev.jiotty.security.OAuth2Tokens.REFRESH_TOKEN;
import static net.yudichev.jiotty.security.OAuth2Tokens.RETRY_INITIAL_INTERVAL;
import static net.yudichev.jiotty.security.OauthErrorBodies.errorBody;
import static net.yudichev.jiotty.security.StoredGrantRevokerImpl.RETRY_MAX_ELAPSED_TIME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StoredGrantRevokerImplTest {
    private static final String CLIENT_ID = "test-client-id";
    private static final String CLIENT_SECRET = "test-client-secret";
    private static final String API_NAME = "TestApi";
    private static final String SCOPE = "test-scope";
    private static final String TOKEN_URL = "http://token-host/token";
    private static final String REVOCATION_URL = "http://token-host/revoke";
    private static final String TOKEN_KEY = OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, SCOPE);
    private static final String OTHER_CLIENT_ID = "other-client-id";
    private static final String OTHER_CLIENT_TOKEN_KEY = OAuth2Tokens.tokenKey(API_NAME, OTHER_CLIENT_ID, SCOPE);
    private static final String OTHER_CLIENT_REFRESH_TOKEN = "other-client-rt";
    private static final Instant NOW = Instant.parse("2025-01-01T00:00:00Z");
    private static final String STORED_REFRESH_TOKEN = "stored-rt";
    private static final String ROTATED_REFRESH_TOKEN = "rotated-rt";
    private static final String LAST_REFRESH_TOKEN = "last-rt";
    /// Stands for the hash that [OAuth2TokenManager#identifyResourceOwner] records for the resource owner of a token.
    private static final String OWNER_HASH = "owner-hash";

    private final ProgrammableClock clock = new ProgrammableClock();
    private final InMemoryVarStore varStore = new InMemoryVarStore();
    private final InMemoryVarStore otherVarStore = new InMemoryVarStore();
    private final List<Request> requestLog = new ArrayList<>();
    /// The answers to successive requests; once one is left it answers every further request. A `null` answer leaves its request pending.
    private final Queue<Function<Request, @Nullable Response>> answers = new ArrayDeque<>();
    private @Nullable Callback pendingCallback;
    @Mock
    private OkHttpClient httpClient;
    @Mock
    private Call call;
    /// The revoker the test started, stopped after it.
    private @Nullable StoredGrantRevokerImpl startedRevoker;

    @BeforeEach
    void setUp() {
        clock.setTimeAndTick(NOW);
    }

    @AfterEach
    void tearDown() {
        if (startedRevoker != null) {
            startedRevoker.stop();
        }
    }

    @Test
    void noStoredToken_endsWithoutARequest() {
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of());
        assertThat(requestLog).isEmpty();
    }

    /// The second refresh spends the token the first brought back, which ends the stored token's grace period at once.
    @Test
    void rotation_refreshesTwiceWithTheTokenTheFirstBroughtBack_thenDeletesTheStoredToken() {
        storeToken(STORED_REFRESH_TOKEN);
        answerWithToken(ROTATED_REFRESH_TOKEN);
        answerWithToken(LAST_REFRESH_TOKEN);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertThat(requestLog).hasSize(ROTATIONS)
                              .allSatisfy(request -> assertThat(request.url()).hasToString(TOKEN_URL))
                              .extracting(OkHttpStubs::formValuesByFieldName)
                              .containsExactly(refreshGrant(STORED_REFRESH_TOKEN), refreshGrant(ROTATED_REFRESH_TOKEN));
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, TOKEN_KEY)).isEmpty();
    }

    @Test
    void rfc7009_postsTheStoredRefreshTokenToTheRevocationEndpoint() {
        storeToken(STORED_REFRESH_TOKEN);
        answer(OK_200, "");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.of(REVOCATION_URL));

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertThat(requestLog).singleElement().satisfies(request -> {
            assertThat(request.url()).hasToString(REVOCATION_URL);
            assertThat(formValuesByFieldName(request)).containsEntry(TOKEN_PARAM, STORED_REFRESH_TOKEN);
        });
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, TOKEN_KEY)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"401, " + INVALID_GRANT_ERROR + ", ENDED", "400, invalid_client, REFUSED"})
    void aFinalAnswer_returnsItsOutcomeAndDeletesTheStoredToken(int status, String error, Result expectedResult) {
        storeToken(STORED_REFRESH_TOKEN);
        answer(status, errorBody(error));
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(expectedResult));
        assertThat(requestLog).hasSize(1);
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, TOKEN_KEY)).isEmpty();
    }

    @Test
    void transientFailure_isRetried() {
        storeToken(STORED_REFRESH_TOKEN);
        answer(SERVICE_UNAVAILABLE_503, "");
        answerWithToken(ROTATED_REFRESH_TOKEN);
        answerWithToken(LAST_REFRESH_TOKEN);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();
        assertThat(revocation).isNotDone();

        advancePastTheFirstRetry();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertThat(requestLog).hasSize(1 + ROTATIONS);
    }

    /// Every request failed with a server error until the retry budget had passed. The grant may therefore still be in place, and the token stays for a later
    /// call. That call needs the hash of the resource owner to recognise a shared grant.
    @Test
    void retryBudgetSpent_isUnreachableAndKeepsTheStoredTokenAndItsOwnerHash() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        Set<String> storedKeys = varStore.allKeys();
        answer(SERVICE_UNAVAILABLE_503, "");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        spendTheRetryBudget();

        assertThat(revocation).isCompletedWithValue(List.of(Result.UNREACHABLE));
        assertThat(requestLog.size()).as("the revocation was retried before giving up").isGreaterThan(1);
        assertThat(varStore.allKeys()).isEqualTo(storedKeys);
    }

    @Test
    void rotationAnsweredWithoutARefreshToken_isRefused() {
        storeToken(STORED_REFRESH_TOKEN);
        answer(OK_200, """
                       {"access_token": "at", "expires_in": 3600, "token_type": "Bearer"}""");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.REFUSED));
        assertThat(requestLog).hasSize(1);
    }

    /// A reconnect storing a fresh token while the old grant is being revoked must not lose it.
    @Test
    void aTokenStoredSinceTheRevocationBegan_isLeftInPlace() {
        storeToken(STORED_REFRESH_TOKEN);
        answers.add(_ -> null);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());
        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();
        storeToken("fresh-rt");

        answerPending(UNAUTHORIZED_401, errorBody(INVALID_GRANT_ERROR));
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertHoldsTheFreshToken();
    }

    /// A reconnect on another thread can replace the stored token at any moment before the deletion.
    @Test
    void aTokenStoredJustBeforeTheDeletion_isLeftInPlace() {
        storeToken(STORED_REFRESH_TOKEN);
        answer(OK_200, "");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.of(REVOCATION_URL));

        CompletableFuture<List<Result>> revocation = revoker.revoke(createStoreThatReceivesAFreshTokenBeforeAnUpdate());
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertHoldsTheFreshToken();
    }

    /// A reconnect can replace an unreadable token on another thread at any moment before the deletion.
    @Test
    void aTokenStoredJustBeforeTheDeletionOfAnUnreadableToken_isLeftInPlace() {
        varStore.saveValueEncrypted(TOKEN_KEY, "not-a-token");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(createStoreThatReceivesAFreshTokenBeforeAnUpdate());
        clock.tick();

        assertFailedWith(revocation, UnreadableValueException.class);
        assertHoldsTheFreshToken();
    }

    private VarStore createStoreThatReceivesAFreshTokenBeforeAnUpdate() {
        VarStore store = spy(varStore);
        doAnswer(invocation -> {
            storeToken("fresh-rt");
            return invocation.callRealMethod();
        }).when(store).update(any());
        return store;
    }

    private void assertHoldsTheFreshToken() {
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, TOKEN_KEY)).hasValueSatisfying(
                token -> assertThat(token.refreshToken()).isEqualTo("fresh-rt"));
    }

    @Test
    void stoppingMidRetry_leavesTheRevocationPendingAndTheTokenStored() {
        storeToken(STORED_REFRESH_TOKEN);
        answer(SERVICE_UNAVAILABLE_503, "");
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());
        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();
        assertThat(revocation).isNotDone();

        revoker.stop();
        spendTheRetryBudget();

        assertThat(revocation).isNotDone();
        assertThat(varStore.readValueEncrypted(OauthAccessToken.class, TOKEN_KEY)).isPresent();
    }

    @Test
    void revokeOnAStoppedRevoker_neverCompletes() {
        storeToken(STORED_REFRESH_TOKEN);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());
        revoker.stop();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isNotDone();
        assertThat(requestLog).isEmpty();
    }

    @Test
    void anAnswerWhoseBodyCannotBeRead_isRetried(@Mock ResponseBody unreadable) throws IOException {
        storeToken(STORED_REFRESH_TOKEN);
        when(unreadable.string()).thenThrow(new IOException("connection reset mid-body"));
        answers.add(request -> response(request, BAD_REQUEST_400, "").newBuilder().body(unreadable).build());
        answerWithToken(ROTATED_REFRESH_TOKEN);
        answerWithToken(LAST_REFRESH_TOKEN);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();
        advancePastTheFirstRetry();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertThat(requestLog).hasSize(1 + ROTATIONS);
    }

    /// The grant has ended but the token is still stored, so the caller has to learn that the deletion it relies on did not happen.
    @Test
    void aStoreThatCannotDeleteTheToken_failsTheRevocation() {
        storeToken(STORED_REFRESH_TOKEN);
        answerWithToken(ROTATED_REFRESH_TOKEN);
        answerWithToken(LAST_REFRESH_TOKEN);
        varStore.failNextClearWith(new IllegalStateException("store unavailable"));
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertFailedWith(revocation, IllegalStateException.class);
    }

    /// The failed call returns no outcome, so the next call must return the refusal of the first token. That call also needs the hash of the resource owner
    /// to recognise a shared grant.
    @Test
    void aStoreThatCannotDeleteARefusedToken_failsTheRevocationAndKeepsEveryToken() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        storeToken(varStore, OTHER_CLIENT_TOKEN_KEY, OTHER_CLIENT_REFRESH_TOKEN, "other-hash");
        Set<String> storedKeys = varStore.allKeys();
        answerByRefreshToken(Map.of(STORED_REFRESH_TOKEN, BAD_REQUEST_400, OTHER_CLIENT_REFRESH_TOKEN, OK_200));
        // Fails an update after the update has deleted every token.
        VarStore failingStore = spy(varStore);
        doAnswer(invocation -> {
            Consumer<VarStoreTransaction> updater = invocation.getArgument(0);
            varStore.update(transaction -> {
                updater.accept(transaction);
                throw new IllegalStateException("store unavailable");
            });
            return null;
        }).when(failingStore).update(any());
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> failedRevocation = revoker.revoke(failingStore);
        clock.tick();

        assertFailedWith(failedRevocation, IllegalStateException.class);
        assertThat(varStore.allKeys()).isEqualTo(storedKeys);

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertHasOutcomes(revocation, Result.REFUSED, Result.ENDED);
        assertThat(varStore.allKeys()).isEmpty();
    }

    /// Reading the value again would fail again, so keeping it would fail every later call too.
    @Test
    void anUnreadableStoredToken_failsTheRevocationAndIsDeletedWithItsOwnerHash() {
        varStore.saveValueEncrypted(TOKEN_KEY, "not-a-token");
        varStore.saveValue(OAuth2Tokens.ownerHashKey(API_NAME, TOKEN_KEY), OWNER_HASH);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertFailedWith(revocation, UnreadableValueException.class);
        assertThat(varStore.allKeys()).isEmpty();
        assertThat(requestLog).isEmpty();
    }

    /// When the [VarStore] itself fails, the token may still be valid, so the token stays for a later call.
    @Test
    void aStoreThatCannotReadTheToken_failsTheRevocationAndKeepsTheToken() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        Set<String> storedKeys = varStore.allKeys();
        VarStore failingStore = spy(varStore);
        doThrow(new IllegalStateException("store unavailable")).when(failingStore).readValueEncrypted(OauthAccessToken.class, TOKEN_KEY);
        StoredGrantRevokerImpl revoker = startRevoker(Optional.empty());

        CompletableFuture<List<Result>> revocation = revoker.revoke(failingStore);
        clock.tick();

        assertFailedWith(revocation, IllegalStateException.class);
        assertThat(varStore.allKeys()).isEqualTo(storedKeys);
        assertThat(requestLog).isEmpty();
    }

    @Test
    void everyClient_revokesTheTokenOfEachClientOfTheApiAndScope() {
        storeToken(TOKEN_KEY, STORED_REFRESH_TOKEN);
        storeToken(OTHER_CLIENT_TOKEN_KEY, OTHER_CLIENT_REFRESH_TOKEN);
        storeToken(OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, "other-scope"), "other-scope-rt");
        storeToken(OAuth2Tokens.tokenKey("otherApi", CLIENT_ID, SCOPE), "other-api-rt");
        answer(OK_200, "");
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertHasOutcomes(revocation, Result.ENDED, Result.ENDED);
        assertThat(requestLog).extracting(request -> formValuesByFieldName(request).get(TOKEN_PARAM))
                              .containsExactlyInAnyOrder(STORED_REFRESH_TOKEN, OTHER_CLIENT_REFRESH_TOKEN);
        assertThat(varStore.keysStartingWith("")).containsExactlyInAnyOrder(OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, "other-scope"),
                                                                            OAuth2Tokens.tokenKey("otherApi", CLIENT_ID, SCOPE));
    }

    @Test
    void everyClient_withNoTokenOfTheApiAndScope_endsWithoutARequest() {
        storeToken(OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, "other-scope"), "other-scope-rt");
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of());
        assertThat(requestLog).isEmpty();
    }

    @Test
    void everyClient_oneRefusalAndOneEndedGrant_returnsBothOutcomesAndDeletesBothTokens() {
        storeToken(TOKEN_KEY, STORED_REFRESH_TOKEN);
        storeToken(OTHER_CLIENT_TOKEN_KEY, OTHER_CLIENT_REFRESH_TOKEN);
        answerByRefreshToken(Map.of(STORED_REFRESH_TOKEN, OK_200, OTHER_CLIENT_REFRESH_TOKEN, BAD_REQUEST_400));
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertHasOutcomes(revocation, Result.ENDED, Result.REFUSED);
        assertThat(varStore.keysStartingWith("")).isEmpty();
    }

    /// The token with the outcome [Result#UNREACHABLE] stays stored for a later call, and the other token is deleted. The later call therefore cannot return
    /// the outcome of the other token.
    @ParameterizedTest
    @CsvSource({"200, ENDED", "400, REFUSED"})
    void everyClient_oneTokenIsUnreachable_returnsTheOutcomeOfTheOtherTokenToo(int status, Result expectedResult) {
        storeToken(TOKEN_KEY, STORED_REFRESH_TOKEN);
        storeToken(OTHER_CLIENT_TOKEN_KEY, OTHER_CLIENT_REFRESH_TOKEN);
        answerByRefreshToken(Map.of(STORED_REFRESH_TOKEN, status, OTHER_CLIENT_REFRESH_TOKEN, SERVICE_UNAVAILABLE_503));
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        spendTheRetryBudget();

        assertHasOutcomes(revocation, expectedResult, Result.UNREACHABLE);
        assertThat(varStore.keysStartingWith("")).containsExactly(OTHER_CLIENT_TOKEN_KEY);
    }

    /// Every token is read before the first request is sent. If a read failed after a request, the call would fail and the outcome of that request, such as
    /// [Result#REFUSED], would be lost.
    @Test
    void everyClient_anUnreadableToken_failsTheRevocationBeforeAnyRequest() {
        storeToken(TOKEN_KEY, STORED_REFRESH_TOKEN);
        varStore.saveValueEncrypted(OTHER_CLIENT_TOKEN_KEY, "not-a-token");
        answer(BAD_REQUEST_400, errorBody("invalid_request"));
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertFailedWith(revocation, UnreadableValueException.class);
        assertThat(requestLog).isEmpty();
        assertThat(varStore.allKeys()).containsExactly(TOKEN_KEY);

        CompletableFuture<List<Result>> retry = revoker.revoke(varStore);
        clock.tick();

        assertThat(retry).isCompletedWithValue(List.of(Result.REFUSED));
    }

    @Test
    void aRevokerOfOneClient_leavesASharedGrant() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        storeToken(otherVarStore, TOKEN_KEY, "other-store-rt", OWNER_HASH);

        CompletableFuture<List<Result>> revocation = startRevoker(Optional.of(REVOCATION_URL)).revoke(varStore, List.of(otherVarStore));
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.LEFT_SHARED));
        assertThat(requestLog).isEmpty();
        assertThat(varStore.allKeys()).isEmpty();
    }

    /// One revocation can end every grant of the resource owner, including the grants given to other clients.
    ///
    /// @param otherClientId the client of the token in the other [VarStore]
    @ParameterizedTest
    @ValueSource(strings = {CLIENT_ID, OTHER_CLIENT_ID})
    void anotherStoreHoldsATokenOfTheSameOwner_deletesTheTokenAndLeavesTheGrant(String otherClientId) {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        storeToken(otherVarStore, OAuth2Tokens.tokenKey(API_NAME, otherClientId, SCOPE), "other-store-rt", OWNER_HASH);
        Set<String> otherStoreKeys = otherVarStore.allKeys();

        assertThat(revokePassingTheOtherStore()).isCompletedWithValue(List.of(Result.LEFT_SHARED));

        assertThat(requestLog).isEmpty();
        assertThat(varStore.allKeys()).isEmpty();
        assertThat(otherVarStore.allKeys()).isEqualTo(otherStoreKeys);
    }

    /// A revocation reads only the hash of the resource owner from the other [VarStore], so a token there that cannot be read makes no difference.
    @Test
    void anotherStoresToken_isNeverDecrypted() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        otherVarStore.saveValue(TOKEN_KEY, "not-an-encrypted-token");
        otherVarStore.saveValue(OAuth2Tokens.ownerHashKey(API_NAME, TOKEN_KEY), OWNER_HASH);

        assertThat(revokePassingTheOtherStore()).isCompletedWithValue(List.of(Result.LEFT_SHARED));
    }

    /// @param ownerHash      the hash recorded for the resource owner of the token to revoke, or `null` if no hash is recorded
    /// @param otherOwnerHash the hash recorded for the resource owner of the token in the other [VarStore], or `null` if no hash is recorded
    @ParameterizedTest
    @CsvSource(textBlock = """
                           owner-hash, other-hash
                           owner-hash, null
                           null,       owner-hash
                           null,       null""", nullValues = "null")
    void anotherStoreHoldsNoTokenKnownToBeOfTheSameOwner_endsTheGrant(@Nullable String ownerHash, @Nullable String otherOwnerHash) {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, ownerHash);
        storeToken(otherVarStore, TOKEN_KEY, "other-store-rt", otherOwnerHash);
        answer(OK_200, "");

        assertThat(revokePassingTheOtherStore()).isCompletedWithValue(List.of(Result.ENDED));

        assertThat(requestLog).singleElement()
                              .satisfies(request -> assertThat(formValuesByFieldName(request)).containsEntry(TOKEN_PARAM, STORED_REFRESH_TOKEN));
        assertThat(varStore.allKeys()).isEmpty();
    }

    /// The other [VarStore] holds the hash of the same resource owner but no token, so ending the grant breaks nothing there.
    @Test
    void anotherStoreHoldsTheOwnerHashButNoToken_endsTheGrant() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        otherVarStore.saveValue(OAuth2Tokens.ownerHashKey(API_NAME, TOKEN_KEY), OWNER_HASH);
        answer(OK_200, "");

        assertThat(revokePassingTheOtherStore()).isCompletedWithValue(List.of(Result.ENDED));

        assertThat(requestLog).hasSize(1);
    }

    @Test
    void noOtherStores_endsTheGrantOfAnIdentifiedOwner() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        answer(OK_200, "");
        StoredGrantRevokerImpl revoker = startEveryClientRevoker();

        CompletableFuture<List<Result>> revocation = revoker.revoke(varStore);
        clock.tick();

        assertThat(revocation).isCompletedWithValue(List.of(Result.ENDED));
        assertThat(varStore.allKeys()).isEmpty();
    }

    /// The failure hides whether a token in the other [VarStore] shares the grant, so the token to revoke stays for a later call.
    @Test
    void anotherStoreThatFails_failsTheRevocationAndKeepsTheToken() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        Set<String> storedKeys = varStore.allKeys();
        VarStore failingStore = spy(otherVarStore);
        doThrow(new IllegalStateException("store unavailable")).when(failingStore).keysStartingWith(any());

        CompletableFuture<List<Result>> revocation = startEveryClientRevoker().revoke(varStore, List.of(failingStore));
        clock.tick();

        assertFailedWith(revocation, IllegalStateException.class);
        assertThat(requestLog).isEmpty();
        assertThat(varStore.allKeys()).isEqualTo(storedKeys);
    }

    /// An unsalted hash of an email address can be reversed by guessing, so the hash may not reach the log.
    @Test
    void aSharedGrant_isLoggedWithoutTheOwner() {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        storeToken(otherVarStore, TOKEN_KEY, "other-store-rt", OWNER_HASH);

        try (LogCapture log = LogCapture.capture(StoredGrantRevokerImpl.class, Level.TRACE)) {
            assertThat(revokePassingTheOtherStore()).isCompletedWithValue(List.of(Result.LEFT_SHARED));

            assertThat(log.lines()).isNotEmpty()
                                   .allSatisfy(line -> assertThat(line.text()).noneMatch(text -> text.contains(OWNER_HASH)));
        }
    }

    /// @param status the HTTP status with which the authorisation server answers the request to revoke the token whose grant is not shared
    @ParameterizedTest
    @CsvSource({"200, ENDED", "400, REFUSED"})
    void everyClient_oneGrantIsShared_returnsTheOutcomeOfTheOtherTokenToo(int status, Result expectedResult) {
        storeToken(varStore, TOKEN_KEY, STORED_REFRESH_TOKEN, OWNER_HASH);
        storeToken(varStore, OTHER_CLIENT_TOKEN_KEY, OTHER_CLIENT_REFRESH_TOKEN, "other-hash");
        storeToken(otherVarStore, TOKEN_KEY, "other-store-rt", OWNER_HASH);
        answer(status, errorBody("invalid_request"));

        assertHasOutcomes(revokePassingTheOtherStore(), Result.LEFT_SHARED, expectedResult);
        assertThat(varStore.allKeys()).isEmpty();
    }

    private static void assertHasOutcomes(CompletableFuture<List<Result>> revocation, Result... expectedResults) {
        assertThat(revocation).succeedsWithin(Duration.ZERO).asInstanceOf(list(Result.class)).containsExactlyInAnyOrder(expectedResults);
    }

    private static void assertFailedWith(CompletableFuture<List<Result>> revocation, Class<? extends Throwable> expectedRootCauseType) {
        assertThat(revocation).failsWithin(Duration.ZERO)
                              .withThrowableOfType(ExecutionException.class)
                              .withRootCauseInstanceOf(expectedRootCauseType);
    }

    /// Revokes the tokens of every client in the test's [VarStore], passing the second [VarStore] as the one whose tokens must keep working.
    private CompletableFuture<List<Result>> revokePassingTheOtherStore() {
        CompletableFuture<List<Result>> revocation = startEveryClientRevoker().revoke(varStore, List.of(otherVarStore));
        clock.tick();
        return revocation;
    }

    @ParameterizedTest
    @CsvSource({"ENDED, true", "LEFT_SHARED, true", "REFUSED, false", "UNREACHABLE, false"})
    void isSuccessful_isFalseOnlyForAGrantThatMayStillBeInPlaceAndShouldHaveEnded(Result result, boolean expectedSuccessful) {
        assertThat(result.isSuccessful()).isEqualTo(expectedSuccessful);
    }

    @Test
    void areAllSuccessful_needsEveryResultToBeSuccessful() {
        assertThat(Result.areAllSuccessful(List.of())).isTrue();
        assertThat(Result.areAllSuccessful(List.of(Result.ENDED, Result.LEFT_SHARED))).isTrue();
        assertThat(Result.areAllSuccessful(List.of(Result.ENDED, Result.REFUSED))).isFalse();
    }

    @Test
    void withoutARevocationUrl_aClientIdIsRequired() {
        assertThatThrownBy(() -> new StoredGrantRevokerImpl(clock,
                                                            clock,
                                                            Optional.empty(),
                                                            Optional.empty(),
                                                            API_NAME,
                                                            Optional.of(TOKEN_URL),
                                                            Optional.empty(),
                                                            SCOPE,
                                                            new HttpClientFactoryImpl(Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void constructor_apiNameNotInUpperCamelCaseAscii_isRejected() {
        assertThatThrownBy(() -> new StoredGrantRevokerImpl(clock,
                                                            clock,
                                                            Optional.of(CLIENT_ID),
                                                            Optional.empty(),
                                                            "test api",
                                                            Optional.of(TOKEN_URL),
                                                            Optional.empty(),
                                                            SCOPE,
                                                            new HttpClientFactoryImpl(Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'test api'");
    }

    @Test
    void createHttpClient_createsTheClientOfTheOAuth2ServiceOfTheApi(@Mock HttpClientFactory httpClientFactory) {
        when(httpClientFactory.newClient(OAuth2Tokens.httpClientServiceName(API_NAME))).thenReturn(httpClient);
        var revoker = new StoredGrantRevokerImpl(clock,
                                                 clock,
                                                 Optional.of(CLIENT_ID),
                                                 Optional.empty(),
                                                 API_NAME,
                                                 Optional.of(TOKEN_URL),
                                                 Optional.empty(),
                                                 SCOPE,
                                                 httpClientFactory);

        assertThat(revoker.createHttpClient()).isSameAs(httpClient);
    }

    private StoredGrantRevokerImpl startRevoker(Optional<String> revocationUrl) {
        return startRevoker(Optional.of(CLIENT_ID), revocationUrl);
    }

    private StoredGrantRevokerImpl startEveryClientRevoker() {
        return startRevoker(Optional.empty(), Optional.of(REVOCATION_URL));
    }

    private StoredGrantRevokerImpl startRevoker(Optional<String> clientId, Optional<String> revocationUrl) {
        lenient().when(httpClient.newCall(any())).thenAnswer(invocation -> {
            requestLog.add(invocation.getArgument(0));
            return call;
        });
        lenient().doAnswer(invocation -> {
            Callback callback = invocation.getArgument(0);
            Function<Request, @Nullable Response> answer = answers.size() > 1 ? answers.remove() : checkNotNull(answers.peek());
            Response response = answer.apply(requestLog.getLast());
            if (response == null) {
                pendingCallback = callback;
            } else {
                callback.onResponse(call, response);
            }
            return null;
        }).when(call).enqueue(any());
        var revoker = new StoredGrantRevokerImpl(clock,
                                                 clock,
                                                 clientId,
                                                 Optional.of(CLIENT_SECRET),
                                                 API_NAME,
                                                 Optional.of(TOKEN_URL),
                                                 revocationUrl,
                                                 SCOPE,
                                                 new HttpClientFactoryImpl(Optional.empty())) {
            @Override
            OkHttpClient createHttpClient() {
                return httpClient;
            }
        };
        startedRevoker = revoker;
        revoker.start();
        return revoker;
    }

    /// Advances the time until the revoker has sent the first retry. The interval before that retry is random and can exceed
    /// [OAuth2Tokens#RETRY_INITIAL_INTERVAL].
    private void advancePastTheFirstRetry() {
        clock.advanceTimeAndTick(RETRY_INITIAL_INTERVAL.multipliedBy(2));
    }

    /// Advances the time until the revoker has stopped retrying. The revoker gives up at the first failed request after the retry budget has passed. The retry
    /// intervals are random, so the time advances by twice the budget.
    private void spendTheRetryBudget() {
        clock.advanceTimeAndTick(RETRY_MAX_ELAPSED_TIME.multipliedBy(2));
    }

    private void storeToken(String refreshToken) {
        storeToken(TOKEN_KEY, refreshToken);
    }

    private void storeToken(String key, String refreshToken) {
        storeToken(varStore, key, refreshToken, null);
    }

    /// @param ownerHash the hash recorded for the resource owner of the token, or `null` if no hash is recorded
    private static void storeToken(VarStore store, String key, String refreshToken, @Nullable String ownerHash) {
        store.saveValueEncrypted(key, OauthAccessToken.of("at", refreshToken, NOW.plusSeconds(1800)));
        if (ownerHash != null) {
            store.saveValue(OAuth2Tokens.ownerHashKey(API_NAME, key), ownerHash);
        }
    }

    private void answer(int status, String body) {
        answers.add(request -> response(request, status, body));
    }

    /// Answers every RFC 7009 revocation request with an HTTP status that depends on the token in the request.
    ///
    /// @param statusesByRefreshToken the answers:
    /// - the key is the refresh token that the request asks to revoke;
    /// - the value is the HTTP status of the answer.
    private void answerByRefreshToken(Map<String, Integer> statusesByRefreshToken) {
        answers.add(request -> response(request,
                                        statusesByRefreshToken.get(formValuesByFieldName(request).get(TOKEN_PARAM)),
                                        errorBody("invalid_request")));
    }

    private void answerWithToken(String refreshToken) {
        answer(OK_200, """
                       {"access_token": "at", "refresh_token": "%s", "expires_in": 3600, "token_type": "Bearer"}""".formatted(refreshToken));
    }

    /// Delivers an answer to the request whose answer was held back.
    private void answerPending(int status, String body) {
        Callback callback = checkNotNull(pendingCallback);
        pendingCallback = null;
        asUnchecked(() -> callback.onResponse(call, response(requestLog.getLast(), status, body)));
    }

    private static Map<String, String> refreshGrant(String refreshToken) {
        return Map.of(GRANT_TYPE_PARAM, REFRESH_TOKEN,
                      REFRESH_TOKEN, refreshToken,
                      CLIENT_ID_PARAM, CLIENT_ID,
                      CLIENT_SECRET_PARAM, CLIENT_SECRET);
    }
}
