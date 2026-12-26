package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.collect.Maps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.rest.HttpClientFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.function.Function.identity;

/// The meters of the Octopus connector. The timer shows which Octopus API is slow, and how its time grows with the length of the time range that a call
/// requests. The timer is tagged with the API ([OctopusCall]), the range length ([RangeBucket]) and the outcome. The counter shows whether Octopus still
/// serves its API at the address that the connector calls. No meter carries anything that identifies an account or a meter.
///
/// - {@value #CALL_TIMER_NAME} times each call of the connector's API, from the call until the future that it returns completes: every page, the token
///   request, every retry and the waits between retries. Its outcome is {@value #SUCCESS_OUTCOME} or {@value #FAILURE_OUTCOME}.
/// - {@value #ADDRESS_CHECK_COUNTER_NAME} counts the checks of the API address, tagged with their [AddressCheckOutcome] alone. A move of the Octopus API
///   to another address shows in this counter before any endpoint answers 410. Every outcome's counter is registered at construction. Each series
///   therefore exists from start-up, at zero until that outcome first occurs.
///
/// Each HTTP request is timed in {@value HttpClientFactory#REQUEST_TIMER_NAME}, which carries the API and the range length as its {@value #CALL_TAG} and
/// {@value #WINDOW_TAG} tags.
final class OctopusApiMetrics {
    static final String CALL_TIMER_NAME = "octopus_api_call_seconds";
    static final String ADDRESS_CHECK_COUNTER_NAME = "octopus_api_address_checks_total";
    public static final String CALL_TAG = "call";
    public static final String WINDOW_TAG = "window";
    static final String OUTCOME_TAG = "outcome";
    static final String SUCCESS_OUTCOME = "success";
    static final String FAILURE_OUTCOME = "failure";

    private final MeterRegistry meterRegistry;
    private final TaskFailureReporter taskFailureReporter;
    // Approved concurrency: the threads that complete the futures of concurrent calls; the user approved this map with the plan for these meters.
    private final ConcurrentMap<TimerKey, Timer> callTimersByKey = new ConcurrentHashMap<>();
    private final Map<AddressCheckOutcome, Counter> addressCheckCountersByOutcome;

    /// @param taskFailureReporter receives each failure of [#timeCall] to record a time
    public OctopusApiMetrics(MeterRegistry meterRegistry, TaskFailureReporter taskFailureReporter) {
        this.meterRegistry = checkNotNull(meterRegistry);
        this.taskFailureReporter = checkNotNull(taskFailureReporter);
        addressCheckCountersByOutcome = Stream.of(AddressCheckOutcome.values())
                                              .collect(Maps.<AddressCheckOutcome, AddressCheckOutcome, Counter>toImmutableEnumMap(
                                                      identity(),
                                                      outcome -> meterRegistry.counter(ADDRESS_CHECK_COUNTER_NAME, OUTCOME_TAG, outcome.tagValue())));
    }

    /// Counts one check of the API address that ended with `outcome`.
    public void recordAddressCheck(AddressCheckOutcome outcome) {
        addressCheckCountersByOutcome.get(outcome).increment();
    }

    /// Runs `action` and times it, from now until the future that it returns completes.
    ///
    /// A failure to record the time goes to the [TaskFailureReporter] that this class was created with, and leaves the future unchanged.
    ///
    /// @param <T> the type of the call's result
    /// @param tag the API that `action` calls, and the length of the time range that it requests
    /// @return the future that `action` returns
    public <T> CompletableFuture<T> timeCall(Supplier<? extends CompletableFuture<T>> action, OctopusRequestTag tag) {
        Timer.Sample sample = Timer.start(meterRegistry);
        CompletableFuture<T> future = action.get();
        future.whenComplete((_, failure) -> {
            try {
                sample.stop(callTimer(new TimerKey(tag.call(), tag.window(), failure == null ? SUCCESS_OUTCOME : FAILURE_OUTCOME)));
            } catch (RuntimeException e) {
                taskFailureReporter.onTaskException("Recording the time of an Octopus API call", e);
            }
        });
        return future;
    }

    // Approved concurrency: looks up and adds timers in callTimersByKey, on the threads that complete the futures of concurrent calls.
    private Timer callTimer(TimerKey key) {
        return callTimersByKey.computeIfAbsent(key, _ -> Timer.builder(CALL_TIMER_NAME)
                                                              .tags(CALL_TAG,
                                                                    key.call().metricTagValue(),
                                                                    WINDOW_TAG,
                                                                    key.window().metricTagValue(),
                                                                    OUTCOME_TAG,
                                                                    key.outcome())
                                                              .publishPercentileHistogram()
                                                              .register(meterRegistry));
    }

    private record TimerKey(OctopusCall call, RangeBucket window, String outcome) {}
}
