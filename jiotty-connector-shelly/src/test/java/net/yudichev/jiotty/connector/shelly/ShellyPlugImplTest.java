package net.yudichev.jiotty.connector.shelly;

import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.ExecutorFactoryImpl;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.backoff.RetryableOperationExecutor;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import net.yudichev.jiotty.common.rest.OkHttpStubs.PendingCall;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubDeferredCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.takeOnlyPendingCall;
import static net.yudichev.jiotty.connector.shelly.ShellyPlugImpl.SAMPLING_PERIOD;
import static net.yudichev.jiotty.connector.shelly.SwitchEnergyStatus.of;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ShellyPlugImplTest {

    private ProgrammableClock clock;
    private ShellyPlugImpl plug;
    @Mock
    private OkHttpClient httpClient;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        plug = createPlug(clock);
    }

    @Test
    void sampleAggregator() {
        var a = plug.new SampleAggregator();

        assertThat(a.processResponse(of(3 * 60, List.of(3.0, 2.0, 1.0)))).isFalse();
        assertThat(a.processResponse(of(4 * 60, List.of(4.0, 3.0, 2.0)))).isFalse();
        assertThat(a.processResponse(of(9 * 60, List.of(9.0, 8.0, 7.0)))).isFalse(); // missed 1 minute
        assertThat(a.processResponse(of(10 * 60 + 15, List.of(10.0, 9.0, 8.0)))).isFalse(); // misaligned time shifted by 15s
        assertThat(a.processResponse(of(11 * 60, List.of(11.0, 10.0)))).isFalse(); // only 2 elements in array

        /*
           time  -> 0 | | | 1 | | | 2 | | | 3 | | | 4 | | | 5 | | | 6 | | | 7 | | | 8 | | | 9 | | | 10 | | | 11
           value -> 1       2       3       4                       7       8 8     9  9        10  10       11
         */

        assertThat(a.generateConsumptionCurve()).hasValue(new ShellyPlug.ConsumptionCurve(Instant.ofEpochSecond(0), List.of(
                1.0, 2.0, 3.0, 4.0, 4.0, 7.0, 7.0, 8.0, 9.0, 10.0, 11.0
        )));
    }

    @Test
    void startAfterFailure(@Mock Consumer<String> errorHandler, @Mock Call call) {
        when(httpClient.newCall(any())).thenReturn(call);
        AtomicInteger counter = new AtomicInteger();
        when(call.request()).thenReturn(new Request.Builder().method("GET", null).url("http://host:1234").build());
        doAnswer(invocation -> {
            Callback callback = invocation.getArgument(0);
            callback.onFailure(call, new IOException("no route to host " + counter.incrementAndGet()));
            return null;
        }).when(call).enqueue(any());
        plug.start();
        clock.tick();

        var consumptionMeasurement = plug.startMeasuringConsumption(errorHandler);
        clock.tick();
        verify(httpClient).newCall(any());
        verify(errorHandler).accept(contains("no route to host 1"));
        assertThatThrownBy(consumptionMeasurement::stop).hasMessageContaining("already stopped or failed");

        reset(errorHandler);
        plug.startMeasuringConsumption(errorHandler);
        clock.tick();
        verify(httpClient, times(2)).newCall(any());
        verify(errorHandler).accept(contains("no route to host 2"));
        assertThatThrownBy(consumptionMeasurement::stop).hasMessageContaining("already stopped or failed");
    }

    @Test
    void measurement_samplesEveryMinuteUntilStopped(@Mock Consumer<String> errorHandler) {
        List<Request> requests = stubCalls(httpClient, request -> statusResponse(request, List.of(1.0)));
        plug.start();

        ShellyPlug.ConsumptionMeasurement measurement = plug.startMeasuringConsumption(errorHandler);
        clock.tick();
        assertThatThrownBy(() -> plug.startMeasuringConsumption(errorHandler)).hasMessageContaining("Already started");
        clock.advanceTimeAndTick(SAMPLING_PERIOD);
        assertThat(requests).hasSize(2);

        var expectedCurve = new ShellyPlug.ConsumptionCurve(Instant.EPOCH, List.of(1.0));
        assertThat(measurement.snap()).hasValue(expectedCurve);
        assertThat(measurement.stop()).hasValue(expectedCurve);
        clock.advanceTimeAndTick(SAMPLING_PERIOD);
        assertThat(requests).hasSize(2);
        verifyNoInteractions(errorHandler);
    }

    @Test
    void measurement_responseArrivesAfterTheNextSampleIsDue_samplesAtOnce(@Mock Consumer<String> errorHandler) {
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);
        plug.start();
        plug.startMeasuringConsumption(errorHandler);
        clock.tick();
        PendingCall lateCall = takeOnlyPendingCall(pendingCalls);

        clock.advanceTimeAndTick(SAMPLING_PERIOD.multipliedBy(3).dividedBy(2));
        lateCall.respond(OK_200, Json.stringify(statusWith(List.of(1.0))));
        clock.tick();

        assertThat(pendingCalls).hasSize(1);
    }

    @Test
    void measurement_exceedsTheMaximumSampleCount_fails(@Mock Consumer<String> errorHandler) {
        stubCalls(httpClient, request -> statusResponse(request, Collections.nCopies(ShellyPlugImpl.SampleAggregator.MAX_SAMPLE_COUNT + 1, 1.0)));
        plug.start();

        ShellyPlug.ConsumptionMeasurement measurement = plug.startMeasuringConsumption(errorHandler);
        clock.tick();

        verify(errorHandler).accept(contains("exceeded max size"));
        assertThatThrownBy(measurement::snap).hasMessageContaining("already stopped or failed");
    }

    @Test
    void measurement_stoppedBeforeTheResponseArrives_discardsTheResponse(@Mock Consumer<String> errorHandler) {
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);
        plug.start();
        ShellyPlug.ConsumptionMeasurement measurement = plug.startMeasuringConsumption(errorHandler);
        clock.tick();

        assertThat(measurement.stop()).isEmpty();
        takeOnlyPendingCall(pendingCalls).fail(new IOException("no route to host"));
        clock.tick();

        verifyNoInteractions(errorHandler);
    }

    @Test
    void measurement_errorHandlerThrows_theExceptionReachesTheExecutor(@Mock Consumer<String> errorHandler) {
        stubCalls(httpClient, request -> response(request, SERVICE_UNAVAILABLE_503, "{}"));
        doThrow(new RuntimeException("handler failed")).when(errorHandler).accept(any());
        plug.start();

        plug.startMeasuringConsumption(errorHandler);

        assertThatThrownBy(clock::tick).hasMessageContaining("handler failed");
    }

    @Test
    void stop_whileASampleFails_doesNotWaitForTheSample(@Mock Consumer<String> errorHandler) {
        var executors = new ArrayList<SchedulingExecutor>();
        var executorFactory = new ExecutorFactoryImpl();
        ShellyPlugImpl plugWithRealExecutor = createPlug((name, family, maxQueueSize) -> {
            SchedulingExecutor executor = executorFactory.createSingleThreadedSchedulingExecutor(name, family, maxQueueSize);
            executors.add(executor);
            return executor;
        });
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);
        doAnswer(_ -> {
            takeOnlyPendingCall(pendingCalls).fail(new IOException("interrupted by the shutdown"));
            return new Dispatcher();
        }).when(httpClient).dispatcher();
        plugWithRealExecutor.start();
        plugWithRealExecutor.startMeasuringConsumption(errorHandler);
        assertThat(executors.getFirst().submit(() -> {})).succeedsWithin(Duration.ofSeconds(5));

        assertThat(CompletableFuture.runAsync(plugWithRealExecutor::stop)).succeedsWithin(Duration.ofSeconds(5));

        verifyNoInteractions(errorHandler);
    }

    @Test
    void powerOnAndPowerOff_returnThePreviousState() {
        String responseBody = Json.stringify(SwitchSetResponse.builder().setWasOn(true).build());
        List<Request> requests = stubCalls(httpClient, request -> response(request, OK_200, responseBody));
        plug.start();

        assertThat(plug.powerOn()).succeedsWithin(Duration.ZERO).isEqualTo(true);
        assertThat(plug.powerOff()).succeedsWithin(Duration.ZERO).isEqualTo(true);

        assertThat(requests).extracting(request -> request.url().toString())
                            .containsExactly("http://host/rpc/Switch.Set?id=0&on=true", "http://host/rpc/Switch.Set?id=0&on=false");
    }

    @Test
    void getStatus_returnsTheStatusOfTheSwitch() {
        stubCalls(httpClient, request -> statusResponse(request, List.of(1.0)));
        plug.start();

        assertThat(plug.getStatus()).succeedsWithin(Duration.ZERO).isEqualTo(statusWith(List.of(1.0)));
    }

    @Test
    void callsAfterStop_returnFuturesThatNeverComplete() {
        stubCalls(httpClient, request -> response(request, OK_200, "{}"));
        plug.start();
        plug.stop();

        assertThat(plug.powerOn()).isNotDone();
        assertThat(plug.getStatus()).isNotDone();
    }

    @Test
    void createHttpClient_createsTheClientOfTheShellyService(@Mock HttpClientFactory httpClientFactory) {
        when(httpClientFactory.newClient(ShellyPlugImpl.HTTP_SERVICE)).thenReturn(httpClient);
        var plugWithFactory = new ShellyPlugImpl("host", clock, RetryableOperationExecutor.NO_RETRIES, clock, httpClientFactory);

        assertThat(plugWithFactory.createHttpClient()).isSameAs(httpClient);
    }

    private ShellyPlugImpl createPlug(ExecutorFactory executorFactory) {
        return new ShellyPlugImpl("host", executorFactory, RetryableOperationExecutor.NO_RETRIES, clock, new HttpClientFactoryImpl(Optional.empty())) {
            @Override
            OkHttpClient createHttpClient() {
                return httpClient;
            }
        };
    }

    private static Response statusResponse(Request request, List<Double> mWHoursByMinute) {
        return response(request, OK_200, Json.stringify(statusWith(mWHoursByMinute)));
    }

    /// @return a status whose newest minute starts at [Instant#EPOCH]
    private static SwitchStatus statusWith(List<Double> mWHoursByMinute) {
        return SwitchStatus.builder().setEnergyStatus(of(60, mWHoursByMinute)).build();
    }
}