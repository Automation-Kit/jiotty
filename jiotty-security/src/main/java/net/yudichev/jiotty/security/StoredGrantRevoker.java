package net.yudichev.jiotty.security;

import net.yudichev.jiotty.persistence.varstore.VarStore;

import java.util.concurrent.CompletableFuture;

/// Ends the grant behind a token an [OAuth2TokenManager] stored and that manager must no longer be running. One instance serves every var store holding a
/// token for the same API and scope, and either one client's token or the tokens of every client.
public interface StoredGrantRevoker {
    /// Asks the authorisation server to end the grant behind each token that this revoker serves in `varStore`, then deletes that token. A token stays
    /// stored in these cases:
    /// - a token stored since the request has replaced the revoked token, and the replacement stays in place;
    /// - the authorisation server could not be asked within the retry budget, and the token stays for a later call.
    ///
    /// @return the outcome, or the most urgent outcome when there are several tokens. The future fails when `varStore` fails or when a stored token cannot
    ///         be read, and an unreadable token is deleted first
    CompletableFuture<Result> revoke(VarStore varStore);

    /// How a revocation ended.
    enum Result {
        /// The authorisation server ended the grant, or answered that it had already ended.
        ENDED,
        /// No token was stored, so there was no grant to end.
        NOTHING_STORED,
        /// The authorisation server refused to end the grant; the token is deleted, since asking again would be refused again.
        REFUSED,
        /// The authorisation server could not be reached, or kept answering with a server-side or rate-limit failure, until the retry budget was spent; the
        /// token is kept, so a later call tries again.
        UNREACHABLE
    }
}
