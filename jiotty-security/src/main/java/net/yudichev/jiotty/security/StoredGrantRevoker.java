package net.yudichev.jiotty.security;

import com.google.common.collect.ImmutableList;
import net.yudichev.jiotty.persistence.varstore.VarStore;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/// A service that ends the grants behind tokens that an [OAuth2TokenManager] stored. That manager must be stopped first. One instance serves every [VarStore]
/// that holds a token for the same API and scope. The instance serves either one client's token or the tokens of every client.
public interface StoredGrantRevoker {
    /// Ends grants as [#revoke(VarStore, Collection)] does with no other [VarStore]s.
    ///
    /// @return the outcomes that [#revoke(VarStore, Collection)] returns
    default CompletableFuture<List<Result>> revoke(VarStore varStore) {
        return revoke(varStore, ImmutableList.of());
    }

    /// Sends the authorisation server a request to end the grant behind each token that this revoker serves in `varStore`, then deletes these tokens. A token
    /// stays stored in these cases:
    /// - a token stored since the request has replaced the revoked token, and the replacement stays in place;
    /// - the outcome is [Result#UNREACHABLE], and the token stays for a later call.
    ///
    /// The tokens are deleted together, once every request has an outcome. If `varStore` fails to delete one of the tokens, no token is deleted.
    ///
    /// A token that this revoker serves in `varStore` is deleted if the token cannot be decrypted or parsed. A token stays stored when `varStore` itself fails
    /// to read the token.
    ///
    /// If a token in `varStore` and one in `otherVarStores` give access to the same account at the target system, the grant is left in place, with the outcome
    /// [Result#LEFT_SHARED]. The token in `varStore` is deleted. The tokens compared are those for this revoker's API and scope, whatever their clients. Two
    /// tokens give access to the same account if [OAuth2TokenManager#identifyResourceOwner] recorded the same resource owner for both. A token with no
    /// recorded resource owner matches no other token.
    ///
    /// The record of a token's resource owner is deleted with the token.
    ///
    /// Every token that this revoker serves in `varStore` is read before the first request is sent. A token that cannot be read therefore stops every request.
    ///
    /// @param varStore       holds the tokens whose grants are to end. One revoker serves the [VarStore] of every user, so the [VarStore] is an argument.
    /// @param otherVarStores the [VarStore]s whose tokens must keep working. Some authorisation servers end every grant of an account at once, which would
    ///                       end the grants behind these tokens. The collection must not include `varStore`. These tokens are never decrypted.
    /// @return the outcome for each token that this revoker serves in `varStore`, in no particular order. The list is empty if `varStore` holds no such token.
    CompletableFuture<List<Result>> revoke(VarStore varStore, Collection<VarStore> otherVarStores);

    /// How the revocation of one token's grant ended.
    enum Result {
        /// The authorisation server ended the grant, or answered that it had already ended.
        ENDED(true),
        /// The grant is left in place, because a token in another [VarStore] shares the grant.
        LEFT_SHARED(true),
        /// The authorisation server refused to end the grant. The token is deleted, since another request would be refused again.
        REFUSED(false),
        /// The authorisation server could not be reached, or kept answering with a server-side or rate-limit failure, until the retry budget was spent; the
        /// token is kept, so a later call tries again.
        UNREACHABLE(false);

        private final boolean successful;

        Result(boolean successful) {
            this.successful = successful;
        }

        /// @return `true` if the grant ended, or was left in place because a token in another [VarStore] shares the grant; `false` if the grant should have
        ///         ended and may still be in place
        public boolean isSuccessful() {
            return successful;
        }

        /// @return `true` if every one of `results` [is successful][#isSuccessful], or if there are no `results`
        public static boolean areAllSuccessful(Iterable<Result> results) {
            for (Result result : results) {
                if (!result.isSuccessful()) {
                    return false;
                }
            }
            return true;
        }
    }
}
