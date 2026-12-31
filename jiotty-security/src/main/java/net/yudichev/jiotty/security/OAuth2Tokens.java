package net.yudichev.jiotty.security;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CaseFormat;
import com.google.common.collect.ImmutableSet;
import net.yudichev.jiotty.common.lang.backoff.BackOff;
import net.yudichev.jiotty.common.lang.backoff.ExponentialBackOff;
import net.yudichev.jiotty.common.lang.backoff.NanoClock;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.persistence.varstore.VarStore;
import okhttp3.FormBody;
import okhttp3.RequestBody;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Set;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static java.lang.Math.toIntExact;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;

/// A utility for deriving the [VarStore] keys of OAuth 2 tokens, and for building and retrying requests to an authorisation server.
final class OAuth2Tokens {
    /// The RFC 6749 §5.2 error code for an expired, revoked or already-consumed grant, which is what a password change produces.
    @VisibleForTesting
    static final String INVALID_GRANT_ERROR = "invalid_grant";
    /// Token-endpoint error codes that report the grant itself as invalid. No refresh can succeed after one of them, and the user has to authorise again.
    /// The set holds these codes:
    /// - [#INVALID_GRANT_ERROR];
    /// - the OpenID Connect §3.1.2.6 codes that mean the end user must interact.
    ///
    /// The codes that name a client or deployment fault are absent from the set: `invalid_client`, `unauthorized_client`, `invalid_scope`,
    /// `unsupported_grant_type` and `invalid_request`. A stored credential may be perfectly good when such a fault occurs. Dropping the credential would
    /// make every user of a misconfigured client re-authenticate.
    public static final Set<String> CREDENTIAL_DEAD_ERRORS =
            ImmutableSet.of(INVALID_GRANT_ERROR, "login_required", "consent_required", "interaction_required", "account_selection_required");
    /// The token request parameter that names the kind of grant sent.
    public static final String GRANT_TYPE_PARAM = "grant_type";
    public static final String CLIENT_ID_PARAM = "client_id";
    public static final String CLIENT_SECRET_PARAM = "client_secret";
    /// RFC 6749's name for a refresh token, used as a grant type, a request parameter and an RFC 7009 token type hint.
    public static final String REFRESH_TOKEN = "refresh_token";
    /// The routine statuses of the token and revocation requests. An authorisation server responds with a 400 when one user's grant has expired or been
    /// revoked.
    public static final RoutineHttpStatuses ROUTINE_STATUSES = RoutineHttpStatuses.of(BAD_REQUEST_400);
    @VisibleForTesting
    static final Duration RETRY_INITIAL_INTERVAL = Duration.ofSeconds(5);
    private static final Duration RETRY_MAX_INTERVAL = Duration.ofMinutes(1);
    private static final Pattern API_NAME_PATTERN = Pattern.compile("[A-Z][A-Za-z0-9]*");

    private OAuth2Tokens() {
    }

    /// Checks that `apiName` is in upper camel case and contains only ASCII letters and digits, as [#httpClientServiceName] requires.
    ///
    /// @return the given API name
    /// @throws IllegalArgumentException if `apiName` does not meet these conditions
    public static String checkApiName(String apiName) {
        checkArgument(API_NAME_PATTERN.matcher(apiName).matches(),
                      "the API name must be in upper camel case and contain only ASCII letters and digits, but is '%s'",
                      apiName);
        return apiName;
    }

    /// Names the OAuth 2 HTTP clients of an API.
    ///
    /// @param apiName an API name that [#checkApiName] accepts
    /// @return the [HttpClientFactory] service name of the OAuth 2 HTTP clients for the API `apiName`: `apiName` in snake case followed by `_oauth2`, such as
    ///         `google_calendar_oauth2` for `GoogleCalendar`
    public static String httpClientServiceName(String apiName) {
        return CaseFormat.UPPER_CAMEL.to(CaseFormat.LOWER_UNDERSCORE, apiName) + "_oauth2";
    }

    /// @return the [VarStore] key of the token for this API, client and scope
    public static String tokenKey(String apiName, String clientId, String scope) {
        return tokenKeyPrefix(apiName) + clientId + keySuffix(scope);
    }

    /// Converts a [#tokenKey] to the key of the hash of the resource owner id for the same token.
    ///
    /// @param tokenKey a key that [#tokenKey] returned for `apiName`
    /// @return the [VarStore] key of the hash that [OAuth2TokenManager#identifyResourceOwner] records for the token stored under `tokenKey`
    public static String ownerHashKey(String apiName, String tokenKey) {
        // This prefix differs from tokenKeyPrefix, so no search for the keys of tokens returns the key of a hash.
        return apiName + "Oauth2Owner_" + tokenKey.substring(tokenKeyPrefix(apiName).length());
    }

    /// @return the start of the [VarStore] key of every token for this API, whatever the token's client and scope
    public static String tokenKeyPrefix(String apiName) {
        return apiName + "Oauth2Token_";
    }

    /// @return the end of every [#tokenKey] for this scope, whatever the API and client
    public static String keySuffix(String scope) {
        return "_" + scope;
    }

    /// Builds the form of a refresh-token grant request (RFC 6749 §6).
    ///
    /// @param clientSecret the secret of a confidential client, or `null` for a public client, which has no secret
    public static RequestBody buildRefreshTokenGrant(String refreshToken, String clientId, @Nullable String clientSecret) {
        var formBuilder = new FormBody.Builder()
                .add(GRANT_TYPE_PARAM, REFRESH_TOKEN)
                .add(REFRESH_TOKEN, refreshToken)
                .add(CLIENT_ID_PARAM, clientId);
        if (clientSecret != null) {
            formBuilder.add(CLIENT_SECRET_PARAM, clientSecret);
        }
        return formBuilder.build();
    }

    /// @return a [BackOff] for retrying a failed request to the authorisation server, which stops once `maxElapsedTime` has passed on `nanoClock`
    public static BackOff createRetryBackOff(NanoClock nanoClock, Duration maxElapsedTime) {
        return new ExponentialBackOff.Builder()
                .setInitialIntervalMillis(toIntExact(RETRY_INITIAL_INTERVAL.toMillis()))
                .setMaxIntervalMillis(toIntExact(RETRY_MAX_INTERVAL.toMillis()))
                .setMaxElapsedTimeMillis(toIntExact(maxElapsedTime.toMillis()))
                .setNanoClock(nanoClock)
                .build();
    }
}
