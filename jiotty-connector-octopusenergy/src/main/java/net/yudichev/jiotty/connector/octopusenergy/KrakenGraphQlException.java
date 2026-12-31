package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.collect.ImmutableSet;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

/// The errors that a response of Octopus' Kraken GraphQL API lists for a request, read from the `errors` of the response. The message of this exception
/// consists of the operation name and [#errorCode()], because the message of an error can contain the request's personal values.
final class KrakenGraphQlException extends RuntimeException {
    public static final String NO_ERROR_CODE = "none";
    /// The codes with which Octopus reject the token that authenticated a request.
    private static final ImmutableSet<String> TOKEN_REJECTION_ERROR_CODES = ImmutableSet.of("KT-CT-1139",
                                                                                            "KT-CT-1111",
                                                                                            "KT-CT-1143",
                                                                                            "KT-CT-1134",
                                                                                            "KT-CT-1135",
                                                                                            "OE-0103");

    private final String errorCode;

    /// @param operationName the name of the operation whose response lists the errors, such as {@value OctopusEnergyImpl#TOKEN_OPERATION_NAME}
    /// @param errorCode     the error code that [#errorCode()] returns
    public KrakenGraphQlException(String operationName, String errorCode) {
        super(createMessage(operationName, errorCode));
        this.errorCode = errorCode;
    }

    /// @param operationName the name of the operation whose response lists the errors, such as {@value OctopusEnergyImpl#TOKEN_OPERATION_NAME}
    /// @param errorCode     the error code that [#errorCode()] returns
    /// @param cause         the failure whose causal chain holds the unsuccessful HTTP response that lists the errors
    public KrakenGraphQlException(String operationName, String errorCode, Throwable cause) {
        super(createMessage(operationName, errorCode), checkNotNull(cause));
        this.errorCode = errorCode;
    }

    private static String createMessage(String operationName, String errorCode) {
        checkArgument(!errorCode.isBlank(), "errorCode must be non-blank");
        return "Octopus answered " + checkNotNull(operationName) + " with error code " + errorCode;
    }

    /// @return the first `extensions.errorCode` among the listed errors, or {@value #NO_ERROR_CODE} when the listed errors carry no `extensions.errorCode`
    public String errorCode() {
        return errorCode;
    }

    /// @return `true` if Octopus rejected the token that authenticated the request
    public boolean isTokenRejection() {
        return TOKEN_REJECTION_ERROR_CODES.contains(errorCode);
    }
}
