package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class KrakenGraphQlExceptionTest {
    private static final String OPERATION_NAME = OctopusEnergyImpl.COSTED_CONSUMPTION_OPERATION_NAME;

    @ParameterizedTest
    @MethodSource
    void isTokenRejection_isTrueForTheTokenRejectionCodesAlone(String errorCode, boolean expectedTokenRejection) {
        assertThat(new KrakenGraphQlException(OPERATION_NAME, errorCode).isTokenRejection()).isEqualTo(expectedTokenRejection);
    }

    static Stream<Arguments> isTokenRejection_isTrueForTheTokenRejectionCodesAlone() {
        return Stream.of(arguments("KT-CT-1139", true),
                         arguments("KT-CT-1111", true),
                         arguments("KT-CT-1143", true),
                         arguments("KT-CT-1134", true),
                         arguments("KT-CT-1135", true),
                         arguments("OE-0103", true),
                         arguments("KT-CT-4321", false),
                         arguments(KrakenGraphQlException.NO_ERROR_CODE, false));
    }

    @Test
    void message_namesTheOperationAndTheCode() {
        assertThat(new KrakenGraphQlException(OPERATION_NAME, "KT-CT-4321")).hasMessage("Octopus answered " + OPERATION_NAME + " with error code KT-CT-4321");
    }

    @Test
    void blankErrorCode_throws() {
        //noinspection ThrowableNotThrown the construction is what throws, which the assertion checks
        assertThatThrownBy(() -> new KrakenGraphQlException(OPERATION_NAME, " ")).isInstanceOf(IllegalArgumentException.class);
    }
}
