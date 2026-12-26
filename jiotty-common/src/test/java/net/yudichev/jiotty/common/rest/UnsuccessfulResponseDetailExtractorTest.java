package net.yudichev.jiotty.common.rest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.UnsuccessfulResponseDetailExtractor.OAUTH_ERROR_CODE;
import static org.assertj.core.api.Assertions.assertThat;

class UnsuccessfulResponseDetailExtractorTest {
    @Test
    void oauthErrorCode_extractsTheErrorFieldAlone() {
        assertThat(OAUTH_ERROR_CODE.extract(BAD_REQUEST_400, "{\"error\":\"invalid_grant\",\"error_description\":\"token of user 1\"}"))
                .hasValue("invalid_grant");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "<html>Bad gateway</html>", "[]", "{}", "{\"error\":{\"message\":\"token of user 1\"}}"})
    void oauthErrorCode_bodyIsNoOauthErrorResponse_extractsNothing(String body) {
        assertThat(OAUTH_ERROR_CODE.extract(BAD_REQUEST_400, body)).isEmpty();
    }
}
