package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.persistence.varstore.VarStore;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public interface OAuth2TokenManager {
    /// The client secret, or [Optional#empty()] for a public client that authenticates via PKCE instead.
    Optional<String> clientSecret();

    String clientId();

    String scope();

    Closeable subscribeToAccessTokenState(Consumer<? super AuthState> handler);

    /// Marks the credential as permanently unusable, if `rejectedAccessToken` is still the manager's current access token. The manager then drops the
    /// stored token and notifies subscribers of an [AuthState.PermanentFailure]. A caller that has found by other means that the credential is rejected
    /// thereby forces re-authentication, and the manager stops refreshing the token. A subsequent [#onNewAuthCode] clears the invalidation.
    ///
    /// The call does nothing when `rejectedAccessToken` differs from the current token, which happens in two cases:
    /// - no token has been obtained yet, because an auth-code exchange is still in flight;
    /// - a refresh has already replaced the rejected token.
    ///
    /// In both cases the rejection concerns an earlier credential, and honouring the rejection would tear down a token that was never rejected.
    ///
    /// @param rejectedAccessToken the access token that was rejected; the call takes effect only while this token is the current access token
    /// @param reason              a human-readable description of why the credential was rejected
    void invalidate(String rejectedAccessToken, String reason);

    /// Records which account at the target system the current credential gives access to. OAuth calls the holder of that account the *resource owner*: the
    /// person who logged in and granted the access ([RFC 6749, section 1.1](https://datatracker.ietf.org/doc/html/rfc6749#section-1.1)).
    ///
    /// The record shows whether tokens in different [VarStore]s belong to one account. [StoredGrantRevoker#revoke(VarStore, Collection)] uses the record to
    /// keep the other tokens of that account working, because some authorisation servers end every grant of an account at once. If no resource owner is
    /// recorded for a token, that method treats the token as the only token of its account.
    ///
    /// The call does nothing if `accessToken` is not the current access token.
    ///
    /// @param accessToken     the access token with which `resourceOwnerId` was read
    /// @param resourceOwnerId identifies the account, such as the account's email address. The id must be the same for every credential of that account.
    /// @throws IllegalArgumentException if `resourceOwnerId` is blank
    /// @implSpec An implementation must store a hash of `resourceOwnerId` beside the token, and must never store or log the id. Equal ids must have equal
    ///           hashes in every [VarStore]. The hash must be deleted with the token, and when the token of a new auth code replaces the stored token.
    void identifyResourceOwner(String accessToken, String resourceOwnerId);

    /// Deletes the stored token and asks the authorisation server to revoke the grant behind it, and behind any token a request still in flight brings back,
    /// retrying a transient failure for a bounded time. The token is deleted whatever the authorisation server answers, and the manager accepts no credential
    /// afterwards, so this ends its use.
    ///
    /// @return completes once every grant is revoked, or at once when there is nothing to revoke
    CompletableFuture<Void> revoke();

    /// Supply the new auth code received from the target system after the user logged in. This initiates exchanging this code for an access token.
    default void onNewAuthCode(String authCode, String redirectUri) {
        onNewAuthCode(authCode, redirectUri, Optional.empty());
    }

    /// Supply the new auth code received from the target system after the user logged in, together with the PKCE code verifier that was used to obtain it.
    /// A present `codeVerifier` is sent as `code_verifier` in the token request, beside the client secret when one is configured. This initiates exchanging
    /// this code for an access token.
    void onNewAuthCode(String authCode, String redirectUri, Optional<String> codeVerifier);
}
