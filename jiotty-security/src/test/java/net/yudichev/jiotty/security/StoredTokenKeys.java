package net.yudichev.jiotty.security;

import net.yudichev.jiotty.persistence.varstore.VarStore;

/// A utility for deriving, in tests, the [VarStore] keys under which an [OAuth2TokenManager] stores a token and the hash of the token's resource owner id.
public final class StoredTokenKeys {
    private StoredTokenKeys() {
    }

    /// @return the [VarStore] key of the hash that [OAuth2TokenManager#identifyResourceOwner] records for the token for this API, client and scope
    public static String ownerHashKey(String apiName, String clientId, String scope) {
        return OAuth2Tokens.ownerHashKey(apiName, tokenKey(apiName, clientId, scope));
    }

    /// @return the [VarStore] key of the token for this API, client and scope
    public static String tokenKey(String apiName, String clientId, String scope) {
        return OAuth2Tokens.tokenKey(apiName, clientId, scope);
    }
}
