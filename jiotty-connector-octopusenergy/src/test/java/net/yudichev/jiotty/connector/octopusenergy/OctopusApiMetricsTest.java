package net.yudichev.jiotty.connector.octopusenergy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.rest.RestClients;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OctopusApiMetricsTest {
    private static final OctopusRequestTag TAG = new OctopusRequestTag(OctopusCall.LATEST_COSTED_READING, RangeBucket.THREE_DAYS);
    private static final Request TAGGED_REQUEST = new Request.Builder().url("https://api.example/graphql/").tag(OctopusRequestTag.class, TAG).build();

    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    @Mock
    private Call call;
    @Mock
    private TaskFailureReporter taskFailureReporter;
    private OctopusApiMetrics apiMetrics;
    /// The client of the one test that needs a real one; `null` in every other test.
    private @Nullable OkHttpClient client;

    @BeforeEach
    void setUp() {
        apiMetrics = new OctopusApiMetrics(meterRegistry, taskFailureReporter);
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            RestClients.shutdown(client);
        }
    }

    @ParameterizedTest
    @CsvSource({"200, 2xx", "404, 4xx", "502, 5xx"})
    void request_answered_recordsTheClassOfTheStatus(int status, String outcome) {
        EventListener listener = createListener();

        listener.callStart(call);
        listener.requestHeadersStart(call);
        listener.responseHeadersEnd(call, response(TAGGED_REQUEST, status, "{}"));
        listener.responseBodyEnd(call, 2);
        listener.callEnd(call);

        assertThat(requestTimer(outcome).count()).isEqualTo(1);
        assertThat(meterRegistry.find(OctopusApiMetrics.REQUEST_TIMER_NAME).timers()).hasSize(1);
    }

    @Test
    void request_failedBeforeSendingItsHeaders_isTimedFromTheStartOfTheCall() {
        EventListener listener = createListener();

        listener.callStart(call);
        clock.add(Duration.ofSeconds(1));
        listener.callFailed(call, new IOException("connection refused"));

        assertThat(requestTimer(OctopusApiMetrics.IO_ERROR_OUTCOME).totalTime(SECONDS)).isEqualTo(1.0);
    }

    @Test
    void request_isTimedFromSendingItsHeadersUntilTheWholeAnswerHasBeenRead() {
        EventListener listener = createListener();

        listener.callStart(call);
        // The wait for a free connection.
        clock.add(Duration.ofSeconds(5));
        listener.requestHeadersStart(call);
        clock.add(Duration.ofSeconds(2));
        listener.responseHeadersEnd(call, response(TAGGED_REQUEST, OK_200, "{}"));
        listener.responseBodyEnd(call, 2);
        // The parsing of the answer and the work that follows it.
        clock.add(Duration.ofSeconds(3));
        listener.callEnd(call);

        Timer timer = requestTimer("2xx");
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(SECONDS)).isEqualTo(2.0);
    }

    @Test
    void request_endedBeforeTheWholeAnswerHadBeenRead_isRecordedWhenItEnds() {
        EventListener listener = createListener();

        listener.callStart(call);
        listener.requestHeadersStart(call);
        listener.responseHeadersEnd(call, response(TAGGED_REQUEST, OK_200, "{}"));
        clock.add(Duration.ofSeconds(1));
        listener.callEnd(call);

        assertThat(requestTimer("2xx").totalTime(SECONDS)).isEqualTo(1.0);
    }

    @Test
    void request_failedAfterTheResponseHeaders_isRecordedOnceAsAnIoError() {
        EventListener listener = createListener();

        listener.callStart(call);
        listener.requestHeadersStart(call);
        listener.responseHeadersEnd(call, response(TAGGED_REQUEST, OK_200, "{}"));
        listener.callFailed(call, new IOException("connection reset"));

        assertThat(meterRegistry.find(OctopusApiMetrics.REQUEST_TIMER_NAME).timers()).singleElement()
                                                                                     .satisfies(timer -> {
                                                                                         assertThat(timer.getId().getTag(OctopusApiMetrics.OUTCOME_TAG))
                                                                                                 .isEqualTo(OctopusApiMetrics.IO_ERROR_OUTCOME);
                                                                                         assertThat(timer.count()).isEqualTo(1);
                                                                                     });
    }

    @Test
    void create_untaggedRequest_failsTheAssertion(@Mock Call untaggedCall) {
        when(untaggedCall.request()).thenReturn(new Request.Builder().url("https://api.example/").build());

        assertThatThrownBy(() -> apiMetrics.create(untaggedCall)).isInstanceOf(AssertionError.class);
    }

    @Test
    void clonedCall_carriesTheTagOfTheOriginalRequest() {
        OkHttpClient realClient = new OkHttpClient();
        client = realClient;

        assertThat(realClient.newCall(TAGGED_REQUEST).clone().request().tag(OctopusRequestTag.class)).isEqualTo(TAG);
    }

    @Test
    void timeCall_succeeded_recordsASuccessfulCallOnceTheFutureCompletes() {
        var result = new CompletableFuture<String>();

        CompletableFuture<String> timedFuture = apiMetrics.timeCall(() -> result, TAG);
        clock.add(Duration.ofSeconds(4));
        assertThat(meterRegistry.find(OctopusApiMetrics.CALL_TIMER_NAME).timers()).isEmpty();
        result.complete("answer");

        assertThat(timedFuture).isSameAs(result);
        Timer timer = callTimer(OctopusApiMetrics.SUCCESS_OUTCOME);
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(SECONDS)).isEqualTo(4.0);
    }

    @Test
    void timeCall_failed_recordsAFailedCall() {
        apiMetrics.timeCall(() -> failedFuture(new IOException("connection reset")), TAG);

        assertThat(callTimer(OctopusApiMetrics.FAILURE_OUTCOME).count()).isEqualTo(1);
    }

    @Test
    void timeCall_recordingFails_reportsTheFailureAndLeavesTheResult() {
        // A meter of another type under the timer's name and tags makes the registry refuse the timer.
        meterRegistry.counter(OctopusApiMetrics.CALL_TIMER_NAME,
                              OctopusApiMetrics.CALL_TAG,
                              TAG.call().tagValue(),
                              OctopusApiMetrics.WINDOW_TAG,
                              TAG.window().tagValue(),
                              OctopusApiMetrics.OUTCOME_TAG,
                              OctopusApiMetrics.SUCCESS_OUTCOME);

        CompletableFuture<String> timedFuture = apiMetrics.timeCall(() -> completedFuture("answer"), TAG);

        assertThat(timedFuture).isCompletedWithValue("answer");
        verify(taskFailureReporter).onTaskException(eq("Recording the time of an Octopus API call"), any(IllegalArgumentException.class));
    }

    @Test
    void meters_carryOnlyTheCallWindowAndOutcomeTags() {
        EventListener listener = createListener();
        listener.callStart(call);
        listener.callFailed(call, new IOException("connection refused"));
        apiMetrics.timeCall(() -> completedFuture("answer"), TAG);

        assertMetersCarryOnlyTheCallWindowAndOutcomeTags(meterRegistry, 2);
    }

    /// Asserts that `meterRegistry` holds `meterCount` meters, and that each carries the [OctopusApiMetrics#CALL_TAG], [OctopusApiMetrics#WINDOW_TAG] and
    /// [OctopusApiMetrics#OUTCOME_TAG] tags and no other.
    static void assertMetersCarryOnlyTheCallWindowAndOutcomeTags(MeterRegistry meterRegistry, int meterCount) {
        assertThat(meterRegistry.getMeters()).hasSize(meterCount)
                                             .allSatisfy(meter -> assertThat(meter.getId().getTags()).extracting(Tag::getKey)
                                                                                                     .containsExactlyInAnyOrder(OctopusApiMetrics.CALL_TAG,
                                                                                                                                OctopusApiMetrics.WINDOW_TAG,
                                                                                                                                OctopusApiMetrics.OUTCOME_TAG));
    }

    private EventListener createListener() {
        when(call.request()).thenReturn(TAGGED_REQUEST);
        return apiMetrics.create(call);
    }

    private Timer requestTimer(String outcome) {
        return timer(OctopusApiMetrics.REQUEST_TIMER_NAME, outcome);
    }

    private Timer callTimer(String outcome) {
        return timer(OctopusApiMetrics.CALL_TIMER_NAME, outcome);
    }

    private Timer timer(String name, String outcome) {
        return meterRegistry.get(name)
                            .tags(OctopusApiMetrics.CALL_TAG,
                                  TAG.call().tagValue(),
                                  OctopusApiMetrics.WINDOW_TAG,
                                  TAG.window().tagValue(),
                                  OctopusApiMetrics.OUTCOME_TAG,
                                  outcome)
                            .timer();
    }
}
