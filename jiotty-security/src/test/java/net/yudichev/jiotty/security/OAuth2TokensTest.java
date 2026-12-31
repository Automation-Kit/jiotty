package net.yudichev.jiotty.security;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.lang.backoff.BackOff;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;

import static net.yudichev.jiotty.common.rest.OkHttpStubs.formValuesByFieldName;
import static net.yudichev.jiotty.security.OAuth2Tokens.CLIENT_ID_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.CLIENT_SECRET_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.GRANT_TYPE_PARAM;
import static net.yudichev.jiotty.security.OAuth2Tokens.REFRESH_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class OAuth2TokensTest {
    private static final String API_NAME = "TestApi";
    private static final String CLIENT_ID = "test-client-id";
    private static final String SCOPE = "test-scope";

    /// Tokens that are already stored become unreachable if this key changes.
    @Test
    void tokenKey_holdsTheApiNameTheClientAndTheScope() {
        assertThat(OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, SCOPE)).isEqualTo("TestApiOauth2Token_test-client-id_test-scope")
                                                                     .startsWith(OAuth2Tokens.tokenKeyPrefix(API_NAME))
                                                                     .endsWith(OAuth2Tokens.keySuffix(SCOPE));
    }

    @Test
    void ownerHashKey_differsFromEveryTokenKey() {
        String ownerHashKey = OAuth2Tokens.ownerHashKey(API_NAME, OAuth2Tokens.tokenKey(API_NAME, CLIENT_ID, SCOPE));

        assertThat(ownerHashKey).isEqualTo("TestApiOauth2Owner_test-client-id_test-scope")
                                .doesNotStartWith(OAuth2Tokens.tokenKeyPrefix(API_NAME));
    }

    @ParameterizedTest
    @CsvSource({"GoogleCalendar, google_calendar_oauth2", "Miele, miele_oauth2"})
    void httpClientServiceName_isTheApiNameInSnakeCaseWithAnOauth2Suffix(String apiName, String expectedServiceName) {
        assertThat(OAuth2Tokens.httpClientServiceName(apiName)).isEqualTo(expectedServiceName);
    }

    @Test
    void checkApiName_upperCamelCaseWithDigit_isReturned() {
        assertThat(OAuth2Tokens.checkApiName("TeslaFleet2")).isEqualTo("TeslaFleet2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "miele", "Google Calendar", "Google_Calendar", "Café"})
    void checkApiName_notInUpperCamelCaseAscii_isRejected(String apiName) {
        assertThatThrownBy(() -> OAuth2Tokens.checkApiName(apiName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'" + apiName + "'");
    }

    /// @param clientSecret the secret of a confidential client, or `null` for a public client
    @ParameterizedTest
    @MethodSource
    void buildRefreshTokenGrant_carriesTheSecretOfAConfidentialClient(@Nullable String clientSecret, Map<String, String> expectedValuesByFieldName) {
        Request request = new Request.Builder().url("http://token-host/token")
                                               .post(OAuth2Tokens.buildRefreshTokenGrant("stored-rt", CLIENT_ID, clientSecret))
                                               .build();

        assertThat(formValuesByFieldName(request)).isEqualTo(expectedValuesByFieldName);
    }

    static Stream<Arguments> buildRefreshTokenGrant_carriesTheSecretOfAConfidentialClient() {
        return Stream.of(arguments("test-client-secret", Map.of(GRANT_TYPE_PARAM, REFRESH_TOKEN,
                                                                REFRESH_TOKEN, "stored-rt",
                                                                CLIENT_ID_PARAM, CLIENT_ID,
                                                                CLIENT_SECRET_PARAM, "test-client-secret")),
                         arguments(null, Map.of(GRANT_TYPE_PARAM, REFRESH_TOKEN,
                                                REFRESH_TOKEN, "stored-rt",
                                                CLIENT_ID_PARAM, CLIENT_ID)));
    }

    @Test
    void createRetryBackOff_stopsOnceTheMaxElapsedTimeHasPassed() {
        var clock = new ProgrammableClock();
        Duration maxElapsedTime = OAuth2Tokens.RETRY_INITIAL_INTERVAL.multipliedBy(10);
        BackOff backOff = OAuth2Tokens.createRetryBackOff(clock, maxElapsedTime);

        assertThat(backOff.nextBackOffMillis()).isPositive();

        clock.advanceTimeAndTick(maxElapsedTime.multipliedBy(2));

        assertThat(backOff.nextBackOffMillis()).isEqualTo(BackOff.STOP);
    }
}
