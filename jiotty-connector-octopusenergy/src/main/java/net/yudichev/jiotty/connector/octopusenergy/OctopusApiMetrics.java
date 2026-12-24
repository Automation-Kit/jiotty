package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.collect.Maps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import okhttp3.Call;
import okhttp3.EventListener;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.function.Function.identity;

/// The meters of the Octopus connector. The two timers show which Octopus API is slow, and how its time grows with the length of the time range that a call
/// requests. Each timer is tagged with the API ([OctopusCall]), the range length ([RangeBucket]) and the outcome. The counter shows whether Octopus still
/// serves its API at the address that the connector calls. No meter carries anything that identifies an account or a meter.
///
/// - {@value #REQUEST_TIMER_NAME} times each HTTP exchange: each page, each attempt and each token request. It starts when the request headers are sent,
///   or when the exchange starts if they are never sent. It stops once the whole answer has arrived. The wait for a free connection, the parsing of the
///   answer and the work that follows it are therefore not counted. Its outcome is the class of the response status, such as `2xx`, or
///   {@value #IO_ERROR_OUTCOME} when no answer arrived.
/// - {@value #CALL_TIMER_NAME} times each call of the connector's API, from the call until the future that it returns completes: every page, the token
///   request, every retry and the waits between retries. Its outcome is {@value #SUCCESS_OUTCOME} or {@value #FAILURE_OUTCOME}.
/// - {@value #ADDRESS_CHECK_COUNTER_NAME} counts the checks of the API address, tagged with their [AddressCheckOutcome] alone. A move of the Octopus API
///   to another address shows in this counter before any endpoint answers 410. Every outcome's counter is registered at construction. Each series
///   therefore exists from start-up, at zero until that outcome first occurs.
///
/// This class is the [EventListener.Factory] that times the requests of an HTTP client.
final class OctopusApiMetrics implements EventListener.Factory {
    static final String REQUEST_TIMER_NAME = "octopus_api_request_seconds";
    static final String CALL_TIMER_NAME = "octopus_api_call_seconds";
    static final String ADDRESS_CHECK_COUNTER_NAME = "octopus_api_address_checks_total";
    static final String CALL_TAG = "call";
    static final String WINDOW_TAG = "window";
    static final String OUTCOME_TAG = "outcome";
    static final String IO_ERROR_OUTCOME = "io_error";
    static final String SUCCESS_OUTCOME = "success";
    static final String FAILURE_OUTCOME = "failure";
    /// The outcomes of a request that received a response, indexed by the first digit of its status code.
    private static final String[] STATUS_CLASS_OUTCOMES = {"0xx", "1xx", "2xx", "3xx", "4xx", "5xx", "6xx", "7xx", "8xx", "9xx"};

    private final MeterRegistry meterRegistry;
    private final TaskFailureReporter taskFailureReporter;
    // Approved concurrency: OkHttp's dispatcher threads record requests at once; the user approved this map with the plan for these meters.
    private final ConcurrentMap<TimerKey, Timer> requestTimersByKey = new ConcurrentHashMap<>();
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

    /// Creates the listener that times the request of `call`.
    ///
    /// @return [EventListener#NONE] when the request carries no [OctopusRequestTag], which only a defect in this connector can cause
    @Override
    public EventListener create(Call call) {
        OctopusRequestTag tag = call.request().tag(OctopusRequestTag.class);
        assert tag != null : "every request that this connector sends is tagged";
        // Assertions are off in production, where this check is the one that runs.
        //noinspection ConstantValue
        return tag == null ? EventListener.NONE : new RequestListener(tag);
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
                sample.stop(timer(callTimersByKey,
                                  CALL_TIMER_NAME,
                                  new TimerKey(tag.call(), tag.window(), failure == null ? SUCCESS_OUTCOME : FAILURE_OUTCOME)));
            } catch (RuntimeException e) {
                taskFailureReporter.onTaskException("Recording the time of an Octopus API call", e);
            }
        });
        return future;
    }

    // Approved concurrency: reads the two maps above, on the threads that they name.
    private Timer timer(ConcurrentMap<TimerKey, Timer> timersByKey, String name, TimerKey key) {
        return timersByKey.computeIfAbsent(key, _ -> Timer.builder(name)
                                                          .tags(CALL_TAG,
                                                                key.call().tagValue(),
                                                                WINDOW_TAG,
                                                                key.window().tagValue(),
                                                                OUTCOME_TAG,
                                                                key.outcome())
                                                          .publishPercentileHistogram()
                                                          .register(meterRegistry));
    }

    private record TimerKey(OctopusCall call, RangeBucket window, String outcome) {}

    /// Times one request. OkHttp delivers the events of one call one after another, so one thread at a time reads and writes these fields.
    private final class RequestListener extends EventListener {
        private final OctopusRequestTag tag;
        /// `null` before the call starts and once the time has been recorded.
        private Timer.@Nullable Sample sample;
        /// The class of the response status; `null` until the response headers have arrived.
        private @Nullable String statusClassOutcome;

        RequestListener(OctopusRequestTag tag) {
            this.tag = checkNotNull(tag);
        }

        @Override
        public void callStart(Call call) {
            sample = Timer.start(meterRegistry);
        }

        @Override
        public void requestHeadersStart(Call call) {
            sample = Timer.start(meterRegistry);
        }

        @Override
        public void responseHeadersEnd(Call call, Response response) {
            statusClassOutcome = STATUS_CLASS_OUTCOMES[response.code() / 100 % STATUS_CLASS_OUTCOMES.length];
        }

        @Override
        public void responseBodyEnd(Call call, long byteCount) {
            recordResponse();
        }

        @Override
        public void callFailed(Call call, IOException ioe) {
            record(IO_ERROR_OUTCOME);
        }

        /// Records the time of an exchange that ended before the whole answer had been read.
        @Override
        public void callEnd(Call call) {
            recordResponse();
        }

        private void recordResponse() {
            // OkHttp delivers the response headers before the end of the response body, and ends a call that received no response with callFailed.
            String outcome = statusClassOutcome;
            assert outcome != null : "the response headers have arrived";
            record(outcome);
        }

        private void record(String outcome) {
            Timer.Sample startedSample = sample;
            if (startedSample != null) {
                sample = null;
                startedSample.stop(timer(requestTimersByKey, REQUEST_TIMER_NAME, new TimerKey(tag.call(), tag.window(), outcome)));
            }
        }
    }
}
