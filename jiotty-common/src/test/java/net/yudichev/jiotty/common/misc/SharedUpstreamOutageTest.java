package net.yudichev.jiotty.common.misc;

import com.fasterxml.jackson.databind.exc.ValueInstantiationException;
import com.fasterxml.jackson.databind.type.TypeFactory;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransientConnectionException;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import static net.yudichev.jiotty.common.misc.SharedUpstreamOutage.indicatesSharedOutage;
import static net.yudichev.jiotty.common.misc.SharedUpstreamOutage.indicatesTransientSharedOutage;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_GATEWAY_502;
import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class SharedUpstreamOutageTest {

    static Stream<Arguments> failures() {
        return Stream.of(
                // upstream is struggling for everyone
                arguments(new HttpResponseException(BAD_GATEWAY_502, "Bad Gateway"), true, true),
                // a throttle on the shared key/egress limits every caller at once
                arguments(new HttpResponseException(TOO_MANY_REQUESTS_429, "Too Many Requests"), true, true),
                arguments(new SocketTimeoutException("timed out"), true, true),
                // a connection pool with nothing left to hand out affects every caller of that pool
                arguments(new SQLTransientConnectionException("pool timed out"), true, true),
                // the verdict is read off the whole causal chain, not just the outermost throwable
                arguments(new CompletionException(new HttpResponseException(SERVICE_UNAVAILABLE_503, "Service Unavailable")), true, true),
                arguments(new RuntimeException(new IOException("connection reset")), true, true),
                // an operation that the upstream has withdrawn fails for every caller, and every later attempt fails the same way
                arguments(new UpstreamGoneException("products gone", new HttpResponseException(GONE_410, "moved")), true, false),
                arguments(new CompletionException(new UpstreamGoneException("products gone", new HttpResponseException(GONE_410, "moved"))), true, false),
                // a bare 410 may concern one subject's resource
                arguments(new HttpResponseException(GONE_410, "Gone"), false, false),
                // this caller's own request or data is at fault
                arguments(new HttpResponseException(UNAUTHORIZED_401, "Unauthorized"), false, false),
                arguments(new SQLIntegrityConstraintViolationException("duplicate key"), false, false),
                arguments(new SQLSyntaxErrorException("no such column"), false, false),
                // a response that arrived but could not be parsed is about the payload, although Jackson's exceptions are IOExceptions
                arguments(new RuntimeException("Failed parsing response of 910 chars",
                                               ValueInstantiationException.from(null,
                                                                                "Cannot build Tariff, some of required attributes are not set [validTo]",
                                                                                TypeFactory.defaultInstance().constructType(Object.class))),
                          false,
                          false),
                arguments(new RuntimeException("account response unparseable"), false, false));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void classifiesFailureBySharednessAndTransience(Throwable failure, boolean expectedSharedOutage, boolean expectedTransientSharedOutage) {
        assertThat(indicatesSharedOutage(failure)).isEqualTo(expectedSharedOutage);
        assertThat(indicatesTransientSharedOutage(failure)).isEqualTo(expectedTransientSharedOutage);
    }
}
