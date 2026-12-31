package net.yudichev.jiotty.security;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class OauthAccessTokenTest {
    static Stream<Arguments> toStringOmitsTheTokens() {
        return Stream.of(arguments(named("OauthAccessToken", OauthAccessToken.of("secret-at", "secret-rt", Instant.EPOCH))),
                         arguments(named("OauthAccessTokenResponse", OauthAccessTokenResponse.builder()
                                                                                             .setAccessToken("secret-at")
                                                                                             .setRefreshToken("secret-rt")
                                                                                             .setExpiresInSec(3600)
                                                                                             .build())));
    }

    @ParameterizedTest
    @MethodSource
    void toStringOmitsTheTokens(Object token) {
        assertThat(token.toString()).doesNotContain("secret-at").doesNotContain("secret-rt");
    }
}
