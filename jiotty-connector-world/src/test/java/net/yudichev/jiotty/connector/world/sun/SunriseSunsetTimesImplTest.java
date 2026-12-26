package net.yudichev.jiotty.connector.world.sun;

import net.yudichev.jiotty.common.geo.LatLon;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.OkHttpStubs.PendingCall;
import net.yudichev.jiotty.common.rest.RestClients;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubDeferredCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.takeOnlyPendingCall;
import static net.yudichev.jiotty.common.rest.RestClients.DEFAULT_CALL_RETRY_COUNT;
import static net.yudichev.jiotty.connector.world.sun.SunriseSunsetTimesImpl.API_URL;
import static net.yudichev.jiotty.connector.world.sun.SunriseSunsetTimesImpl.OK_STATUS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SunriseSunsetTimesImplTest {
    private static final LatLon PRECISE_COORDINATES = new LatLon(51.501234, -0.142567);
    private static final SunriseSunsetData TIMES = SunriseSunsetData.builder()
                                                                    .setSunrise(Instant.parse("2026-06-01T03:49:00Z"))
                                                                    .setSunset(Instant.parse("2026-06-01T20:07:00Z"))
                                                                    .setSolarNoon(Instant.parse("2026-06-01T11:58:00Z"))
                                                                    .setDayLengthSeconds(58_680)
                                                                    .setCivilTwilightBegin(Instant.parse("2026-06-01T03:02:00Z"))
                                                                    .setCivilTwilightEnd(Instant.parse("2026-06-01T20:54:00Z"))
                                                                    .setNauticalTwilightBegin(Instant.parse("2026-06-01T01:50:00Z"))
                                                                    .setNauticalTwilightEnd(Instant.parse("2026-06-01T22:06:00Z"))
                                                                    .setAstronomicalTwilightBegin(Instant.parse("1970-01-01T00:00:01Z"))
                                                                    .setAstronomicalTwilightEnd(Instant.parse("1970-01-01T00:00:01Z"))
                                                                    .build();

    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient client;
    private @Nullable SunriseSunsetTimesImpl sunriseSunsetTimes;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(SunriseSunsetTimesImpl.HTTP_SERVICE)).thenReturn(client);
        sunriseSunsetTimes = new SunriseSunsetTimesImpl(httpClientFactory);
        sunriseSunsetTimes.start();
    }

    @AfterEach
    void tearDown() {
        if (sunriseSunsetTimes != null) {
            sunriseSunsetTimes.stop();
        }
    }

    @Test
    void getCurrentSunriseSunset_requestsTheTimesOfTheCoordinates() {
        List<Request> requests = stubResponse(SunriseSunsetResponse.builder().setStatus(OK_STATUS).setResults(TIMES).build());

        CompletableFuture<SunriseSunsetData> times = sunriseSunsetTimes.getCurrentSunriseSunset(PRECISE_COORDINATES);

        assertThat(times).succeedsWithin(Duration.ZERO).isEqualTo(TIMES);
        assertThat(requests).singleElement()
                            .extracting(request -> request.url().toString())
                            .isEqualTo(API_URL + "?lat=51.501234&lng=-0.142567&formatted=0");
    }

    @ParameterizedTest
    @MethodSource
    void getCurrentSunriseSunset_statusNotOkOrNoResults_fails(SunriseSunsetResponse response, String expectedMessage) {
        stubResponse(response);

        CompletableFuture<SunriseSunsetData> times = sunriseSunsetTimes.getCurrentSunriseSunset(PRECISE_COORDINATES);

        assertThat(times).failsWithin(Duration.ZERO)
                         .withThrowableThat()
                         .isInstanceOf(ExecutionException.class)
                         .withMessageContaining(expectedMessage);
    }

    static Stream<Arguments> getCurrentSunriseSunset_statusNotOkOrNoResults_fails() {
        return Stream.of(arguments(SunriseSunsetResponse.builder().setStatus("INVALID_REQUEST").setResults(TIMES).build(), "status not OK in response"),
                         arguments(SunriseSunsetResponse.builder().setStatus(OK_STATUS).build(), "no results in response"));
    }

    @Test
    void getCurrentSunriseSunset_unsuccessfulResponse_theFailureWithholdsTheBody() {
        stubCalls(client, request -> response(request, BAD_REQUEST_400, "no times for user-1"));

        CompletableFuture<SunriseSunsetData> times = sunriseSunsetTimes.getCurrentSunriseSunset(PRECISE_COORDINATES);

        assertThat(times).failsWithin(Duration.ZERO)
                         .withThrowableThat()
                         .isInstanceOf(ExecutionException.class)
                         .withMessageContaining(RestClients.WITHHELD_BODY)
                         .withMessageNotContaining("user-1");
    }

    @Test
    void getCurrentSunriseSunset_afterStop_returnsAFutureThatNeverCompletes() {
        SunriseSunsetTimesImpl sunriseSunsetTimes = this.sunriseSunsetTimes;
        sunriseSunsetTimes.stop();
        this.sunriseSunsetTimes = null;

        assertThat(sunriseSunsetTimes.getCurrentSunriseSunset(PRECISE_COORDINATES)).isNotDone();
    }

    @Test
    void getCurrentSunriseSunset_callFails_theFailureNamesNoCoordinates() {
        List<PendingCall> pendingCalls = stubDeferredCalls(client);
        CompletableFuture<SunriseSunsetData> times = sunriseSunsetTimes.getCurrentSunriseSunset(PRECISE_COORDINATES);

        for (int attempt = 0; attempt <= DEFAULT_CALL_RETRY_COUNT; attempt++) {
            takeOnlyPendingCall(pendingCalls).fail(new IOException("connection reset"));
        }

        assertThat(times).failsWithin(Duration.ZERO)
                         .withThrowableThat()
                         .isInstanceOf(ExecutionException.class)
                         .withMessageContaining(API_URL.toString())
                         .withMessageNotContainingAny("51.501234", "0.142567");
    }

    private List<Request> stubResponse(SunriseSunsetResponse response) {
        return stubCalls(client, request -> response(request, OK_200, Json.stringify(response)));
    }
}
