package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.lang.Json;

/// A utility for building the JSON form of an [OauthErrorResponse].
final class OauthErrorBodies {
    private OauthErrorBodies() {
    }

    static String errorBody(String error) {
        return Json.stringify(OauthErrorResponse.builder().setError(error).build());
    }

    static String errorBody(String error, String description) {
        return Json.stringify(OauthErrorResponse.builder().setError(error).setErrorDescription(description).build());
    }
}
