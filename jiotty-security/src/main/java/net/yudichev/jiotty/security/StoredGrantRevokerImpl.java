package net.yudichev.jiotty.security;

import com.google.common.annotations.VisibleForTesting;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import net.yudichev.jiotty.persistence.varstore.VarStore.UnreadableValueException;
import net.yudichev.jiotty.persistence.varstore.VarStoreTransaction;
import net.yudichev.jiotty.persistence.varstore.VarStoreWriter;
import okhttp3.OkHttpClient;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.lang.CompletableFutures.toFutureOfList;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessageFormattable;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.security.Bindings.ApiName;
import static net.yudichev.jiotty.security.Bindings.ClientID;
import static net.yudichev.jiotty.security.Bindings.ClientSecret;
import static net.yudichev.jiotty.security.Bindings.RevocationUrl;
import static net.yudichev.jiotty.security.Bindings.Scope;
import static net.yudichev.jiotty.security.Bindings.TokenUrl;

public class StoredGrantRevokerImpl extends BaseLifecycleComponent implements StoredGrantRevoker {
    /// Short enough that a caller waiting on the answer — a disconnect, an erasure step — is not held up for long; a revocation that runs out keeps its token
    /// for that caller's own retry.
    @VisibleForTesting
    static final Duration RETRY_MAX_ELAPSED_TIME = Duration.ofMinutes(2);
    private static final Logger logger = LogManager.getLogger(StoredGrantRevokerImpl.class);

    private final ExecutorFactory executorFactory;
    private final CurrentDateTimeProvider currentDateTimeProvider;
    private final String apiName;
    /// The key of the one token this revoker ends the grant of, or `null` when it ends the grant behind every token of its API and scope, whatever the client.
    private final @Nullable String tokenKey;
    private final String tokenKeyPrefix;
    private final String keySuffix;
    private final GrantRevocation.Method method;
    private final HttpClientFactory httpClientFactory;

    private SchedulingExecutor executor;
    private OkHttpClient httpClient;
    private GrantRevocation grantRevocation;

    /// @param clientId the client whose token is revoked, or empty to revoke the token of every client of the API and scope, which needs `revocationUrl`
    /// @param tokenUrl the token endpoint, which a revocation without `revocationUrl` refreshes at and so needs
    @Inject
    public StoredGrantRevokerImpl(ExecutorFactory executorFactory,
                                  CurrentDateTimeProvider currentDateTimeProvider,
                                  @ClientID Optional<String> clientId,
                                  @ClientSecret Optional<String> clientSecret,
                                  @ApiName String apiName,
                                  @TokenUrl Optional<String> tokenUrl,
                                  @RevocationUrl Optional<String> revocationUrl,
                                  @Scope String scope,
                                  HttpClientFactory httpClientFactory) {
        this.executorFactory = checkNotNull(executorFactory);
        this.httpClientFactory = checkNotNull(httpClientFactory);
        this.currentDateTimeProvider = checkNotNull(currentDateTimeProvider);
        this.apiName = OAuth2Tokens.checkApiName(apiName);
        checkNotNull(clientSecret);
        checkNotNull(scope);
        checkArgument(revocationUrl.isPresent() || (clientId.isPresent() && tokenUrl.isPresent()),
                      "%s: a revoker without a revocation URL needs a client id and a token URL",
                      apiName);
        tokenKey = clientId.map(id -> OAuth2Tokens.tokenKey(apiName, id, scope)).orElse(null);
        tokenKeyPrefix = OAuth2Tokens.tokenKeyPrefix(apiName);
        keySuffix = OAuth2Tokens.keySuffix(scope);
        method = revocationUrl.<GrantRevocation.Method>map(GrantRevocation.Method.Rfc7009::new)
                              .orElseGet(() -> new GrantRevocation.Method.Rotation(tokenUrl.orElseThrow(),
                                                                                   clientId.orElseThrow(),
                                                                                   clientSecret.orElse(null)));
    }

    @Override
    protected void doStart() {
        executor = executorFactory.createSingleThreadedSchedulingExecutor(apiName + "-grant-revoker");
        httpClient = createHttpClient();
        grantRevocation = new GrantRevocation(apiName,
                                              method,
                                              httpClient,
                                              executor,
                                              outcome -> executor.tryExecute("revocationOutcome", () -> ifNotStopped(outcome)),
                                              () -> OAuth2Tokens.createRetryBackOff(currentDateTimeProvider, RETRY_MAX_ELAPSED_TIME));
    }

    @Override
    protected void doStop() {
        Closeable.closeSafelyIfNotNull(logger, () -> shutdown(httpClient), executor);
    }

    /// Creates the HTTP client that sends the revocations. Overridden in tests to inject a deterministic fake.
    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(OAuth2Tokens.httpClientServiceName(apiName));
    }

    @Override
    public CompletableFuture<List<Result>> revoke(VarStore varStore, Collection<VarStore> otherVarStores) {
        checkNotNull(varStore);
        checkNotNull(otherVarStores);
        return submitWhileStarted(operation -> executor.submit(operation::get).thenCompose(Function.identity()),
                                  () -> revokeOnExecutor(varStore, otherVarStores));
    }

    /// Revokes concurrently the grants behind the tokens that this revoker serves. Must run on this revoker's own executor thread. The future that
    /// [GrantRevocation#revoke] returns also completes on that thread.
    private CompletableFuture<List<Result>> revokeOnExecutor(VarStore varStore, Collection<VarStore> otherVarStores) {
        Stream<String> servedKeys = tokenKey == null ? tokenKeys(varStore) : Stream.of(tokenKey);
        // Every token is read before the first request is sent. If a read threw after a request was sent, the outcome of that request would be lost.
        var storedTokens = new ArrayList<StoredToken>();
        servedKeys.map(key -> readToken(varStore, key, otherVarStores))
                  .filter(Objects::nonNull)
                  .forEach(storedTokens::add);
        return storedTokens.stream()
                           .map(this::revokeGrant)
                           .collect(toFutureOfList())
                           .thenApply(revocations -> {
                               deleteTokens(varStore, revocations);
                               return revocations.stream().map(TokenRevocation::result).collect(toImmutableList());
                           });
    }

    /// Reads the token stored under `key`. A stored token that cannot be read is deleted before the failure propagates, since reading the token again would
    /// fail again.
    ///
    /// @return the token, or `null` when no token is stored under `key`
    private @Nullable StoredToken readToken(VarStore varStore, String key, Collection<VarStore> otherVarStores) {
        try {
            return varStore.readValueEncrypted(OauthAccessToken.class, key)
                           .map(token -> new StoredToken(key, token, isGrantShared(varStore, key, otherVarStores)))
                           .orElse(null);
        } catch (UnreadableValueException e) {
            varStore.update(transaction -> {
                // A readable token stored since the read above has replaced the unreadable token.
                if (isUnreadable(transaction, key)) {
                    deleteToken(transaction, key);
                }
            });
            logger.info("[{}] unreadable stored token deleted: {}", apiName, humanReadableMessageFormattable(e));
            throw e;
        }
    }

    private boolean isUnreadable(VarStoreTransaction transaction, String key) {
        try {
            transaction.readValueEncrypted(OauthAccessToken.class, key);
            return false;
        } catch (UnreadableValueException e) {
            logger.debug("[{}] stored token is still unreadable: {}", apiName, humanReadableMessageFormattable(e));
            return true;
        }
    }

    /// @return `true` if [OAuth2TokenManager#identifyResourceOwner] recorded the same resource owner for the token stored in `varStore` under `key` and for a
    ///         token in one of `otherVarStores`
    private boolean isGrantShared(VarStore varStore, String key, Collection<VarStore> otherVarStores) {
        if (otherVarStores.isEmpty()) {
            return false;
        }
        String ownerHash = readOwnerHash(varStore, key);
        return ownerHash != null
               && otherVarStores.stream()
                                .anyMatch(other -> tokenKeys(other).anyMatch(otherKey -> ownerHash.equals(readOwnerHash(other, otherKey))));
    }

    /// @return the keys of the tokens stored in `varStore` for this API and scope, whatever the client
    private Stream<String> tokenKeys(VarStore varStore) {
        return varStore.keysStartingWith(tokenKeyPrefix)
                       .stream()
                       .filter(key -> key.endsWith(keySuffix));
    }

    /// @return the hash that [OAuth2TokenManager#identifyResourceOwner] recorded for the token stored under `key`, or `null` when none is recorded
    private @Nullable String readOwnerHash(VarStore varStore, String key) {
        return varStore.readValue(String.class, OAuth2Tokens.ownerHashKey(apiName, key)).orElse(null);
    }

    /// Sends the authorisation server a request to end the grant behind `storedToken`, unless [StoredToken#grantShared] is `true`.
    private CompletableFuture<TokenRevocation> revokeGrant(StoredToken storedToken) {
        if (storedToken.grantShared()) {
            logger.info("[{}] grant left: another var store holds a token of the same owner", apiName);
            return completedFuture(new TokenRevocation(storedToken, Result.LEFT_SHARED));
        }
        return grantRevocation.revoke(storedToken.token().refreshToken()).thenApply(result -> new TokenRevocation(storedToken, result));
    }

    /// Deletes together the token of each of `revocations`, except the tokens that [#isKeptForLater] keeps and the tokens that another token has replaced.
    private void deleteTokens(VarStore varStore, List<TokenRevocation> revocations) {
        var tokensToDelete = new ArrayList<StoredToken>(revocations.size());
        for (TokenRevocation revocation : revocations) {
            if (!isKeptForLater(revocation.result())) {
                tokensToDelete.add(revocation.storedToken());
            }
        }
        if (!tokensToDelete.isEmpty()) {
            varStore.update(transaction -> tokensToDelete.forEach(storedToken -> {
                if (!isReplaced(transaction, storedToken)) {
                    deleteToken(transaction, storedToken.key());
                }
            }));
            logger.info("[{}] revoked tokens removed from the store: {}", apiName, tokensToDelete.size());
        }
    }

    private boolean isKeptForLater(Result result) {
        return switch (result) {
            case UNREACHABLE -> {
                logger.info("[{}] stored token kept for a later revocation", apiName);
                yield true;
            }
            case ENDED, LEFT_SHARED, REFUSED -> false;
        };
    }

    private boolean isReplaced(VarStoreTransaction transaction, StoredToken storedToken) {
        boolean replaced = transaction.readValueEncrypted(OauthAccessToken.class, storedToken.key())
                                      .filter(token -> token.refreshToken().equals(storedToken.token().refreshToken()))
                                      .isEmpty();
        if (replaced) {
            logger.info("[{}] stored token changed since it was read, so left in place", apiName);
        }
        return replaced;
    }

    /// Deletes the token stored under `key`, and the hash that [OAuth2TokenManager#identifyResourceOwner] recorded for the token.
    private void deleteToken(VarStoreWriter writer, String key) {
        writer.clearValue(key);
        writer.clearValue(OAuth2Tokens.ownerHashKey(apiName, key));
    }

    /// @param key         the [VarStore] key of the token
    /// @param token       the token that was stored under `key` when the revocation began
    /// @param grantShared `true` if [#isGrantShared] found the grant shared when the revocation began
    private record StoredToken(String key, OauthAccessToken token, boolean grantShared) {
        private StoredToken {
            checkNotNull(key);
            checkNotNull(token);
        }
    }

    private record TokenRevocation(StoredToken storedToken, Result result) {
        private TokenRevocation {
            checkNotNull(storedToken);
            checkNotNull(result);
        }
    }
}
