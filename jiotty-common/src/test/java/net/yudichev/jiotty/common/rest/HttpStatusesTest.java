package net.yudichev.jiotty.common.rest;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static net.yudichev.jiotty.common.rest.HttpStatuses.isClientError;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isRedirection;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isServerError;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isSuccess;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isValid;
import static org.assertj.core.api.Assertions.assertThat;

class HttpStatusesTest {

    @ParameterizedTest
    @CsvSource({
            // boundaries of the 1xx to 5xx classes
            "99, false",
            "100, true",
            "200, true",
            "599, true",
            "600, false"})
    void classifiesValidityByStatus(int code, boolean expectedValid) {
        assertThat(isValid(code)).isEqualTo(expectedValid);
    }

    @ParameterizedTest
    @CsvSource({
            // boundaries of the 2xx class
            "199, false",
            "200, true",
            "201, true",
            "204, true",
            "299, true",
            "300, false",
            // 4xx and 5xx
            "404, false",
            "503, false"})
    void classifiesSuccessByStatus(int code, boolean expectedSuccess) {
        assertThat(isSuccess(code)).isEqualTo(expectedSuccess);
    }

    @ParameterizedTest
    @CsvSource({
            // boundaries of the 3xx class
            "299, false",
            "300, true",
            "301, true",
            "308, true",
            "399, true",
            "400, false",
            // 5xx
            "503, false"})
    void classifiesRedirectionByStatus(int code, boolean expectedRedirection) {
        assertThat(isRedirection(code)).isEqualTo(expectedRedirection);
    }

    @ParameterizedTest
    @CsvSource({
            // boundaries of the 4xx class
            "399, false",
            "400, true",
            "429, true",
            "499, true",
            "500, false",
            // 2xx
            "200, false"})
    void classifiesClientErrorByStatus(int code, boolean expectedClientError) {
        assertThat(isClientError(code)).isEqualTo(expectedClientError);
    }

    @ParameterizedTest
    @CsvSource({
            // boundaries of the 5xx class
            "499, false",
            "500, true",
            "503, true",
            "599, true",
            "600, false",
            // 2xx and 4xx
            "200, false",
            "429, false"})
    void classifiesServerErrorByStatus(int code, boolean expectedServerError) {
        assertThat(isServerError(code)).isEqualTo(expectedServerError);
    }
}
