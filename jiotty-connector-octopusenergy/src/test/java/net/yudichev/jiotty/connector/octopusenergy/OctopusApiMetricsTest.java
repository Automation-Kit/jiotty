package net.yudichev.jiotty.connector.octopusenergy;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.metrics.PrometheusRegistries.createPrometheusRegistry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class OctopusApiMetricsTest {
    private static final OctopusRequestTag TAG = new OctopusRequestTag(OctopusCall.LATEST_COSTED_READING, RangeBucket.THREE_DAYS);

    private final MockClock clock = new MockClock();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    @Mock
    private TaskFailureReporter taskFailureReporter;
    private OctopusApiMetrics apiMetrics;

    @BeforeEach
    void setUp() {
        apiMetrics = new OctopusApiMetrics(meterRegistry, taskFailureReporter);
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
                              TAG.call().metricTagValue(),
                              OctopusApiMetrics.WINDOW_TAG,
                              TAG.window().metricTagValue(),
                              OctopusApiMetrics.OUTCOME_TAG,
                              OctopusApiMetrics.SUCCESS_OUTCOME);

        CompletableFuture<String> timedFuture = apiMetrics.timeCall(() -> completedFuture("answer"), TAG);

        assertThat(timedFuture).isCompletedWithValue("answer");
        verify(taskFailureReporter).onTaskException(eq("Recording the time of an Octopus API call"), any(IllegalArgumentException.class));
    }

    @Test
    void meters_carryOnlyTheCallWindowAndOutcomeTags() {
        apiMetrics.timeCall(() -> completedFuture("answer"), TAG);
        apiMetrics.timeCall(() -> failedFuture(new IOException("connection reset")), TAG);

        assertTimersCarryOnlyTheCallWindowAndOutcomeTags(meterRegistry, 2);
    }

    @Test
    void callTimer_publishesHistogramBuckets() {
        MeterRegistry prometheusRegistry = createPrometheusRegistry();
        apiMetrics = new OctopusApiMetrics(prometheusRegistry, taskFailureReporter);

        apiMetrics.timeCall(() -> completedFuture("answer"), TAG);

        assertThat(prometheusRegistry.get(OctopusApiMetrics.CALL_TIMER_NAME).timer().takeSnapshot().histogramCounts()).isNotEmpty();
    }

    @Test
    void addressCheckCounters_existAtZeroFromConstruction() {
        assertThat(AddressCheckOutcome.values()).allSatisfy(outcome -> assertThat(addressCheckCounter(meterRegistry, outcome).count()).isZero());
    }

    @Test
    void recordAddressCheck_incrementsTheCounterOfThatOutcomeOnly() {
        apiMetrics.recordAddressCheck(AddressCheckOutcome.DIFFERS);

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.DIFFERS, 1);
    }

    @Test
    void addressCheckCounters_carryOnlyTheOutcomeTag() {
        assertThat(meterRegistry.find(OctopusApiMetrics.ADDRESS_CHECK_COUNTER_NAME).counters())
                .hasSize(AddressCheckOutcome.values().length)
                .allSatisfy(counter -> assertThat(counter.getId().getTags()).extracting(Tag::getKey).containsExactly(OctopusApiMetrics.OUTCOME_TAG));
    }

    /// Asserts that `meterRegistry` holds `timerCount` timers of Octopus API calls, and that each carries the [OctopusApiMetrics#CALL_TAG],
    /// [OctopusApiMetrics#WINDOW_TAG] and [OctopusApiMetrics#OUTCOME_TAG] tags and no other.
    static void assertTimersCarryOnlyTheCallWindowAndOutcomeTags(MeterRegistry meterRegistry, int timerCount) {
        assertThat(meterRegistry.find(OctopusApiMetrics.CALL_TIMER_NAME).timers())
                .hasSize(timerCount)
                .allSatisfy(timer -> assertThat(timer.getId().getTags()).extracting(Tag::getKey)
                                                                        .containsExactlyInAnyOrder(OctopusApiMetrics.CALL_TAG,
                                                                                                   OctopusApiMetrics.WINDOW_TAG,
                                                                                                   OctopusApiMetrics.OUTCOME_TAG));
    }

    /// Asserts that `meterRegistry` counts `count` checks of the API address that ended with `outcome`, and none that ended with any other outcome.
    static void assertOnlyAddressCheckOutcome(MeterRegistry meterRegistry, AddressCheckOutcome outcome, double count) {
        assertThat(addressCheckCounter(meterRegistry, outcome).count()).isEqualTo(count);
        assertThat(EnumSet.complementOf(EnumSet.of(outcome))).allSatisfy(otherOutcome -> assertThat(addressCheckCounter(meterRegistry, otherOutcome).count())
                .as(otherOutcome.tagValue())
                .isZero());
    }

    private static Counter addressCheckCounter(MeterRegistry meterRegistry, AddressCheckOutcome outcome) {
        return meterRegistry.get(OctopusApiMetrics.ADDRESS_CHECK_COUNTER_NAME).tags(OctopusApiMetrics.OUTCOME_TAG, outcome.tagValue()).counter();
    }

    private Timer callTimer(String outcome) {
        return meterRegistry.get(OctopusApiMetrics.CALL_TIMER_NAME)
                            .tags(OctopusApiMetrics.CALL_TAG,
                                  TAG.call().metricTagValue(),
                                  OctopusApiMetrics.WINDOW_TAG,
                                  TAG.window().metricTagValue(),
                                  OctopusApiMetrics.OUTCOME_TAG,
                                  outcome)
                            .timer();
    }
}
