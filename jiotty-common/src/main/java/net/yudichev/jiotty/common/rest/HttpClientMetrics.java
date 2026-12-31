package net.yudichev.jiotty.common.rest;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import okhttp3.Authenticator;
import okhttp3.Call;
import okhttp3.Dispatcher;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.function.Function.identity;

/// The meters of a set of HTTP clients. The {@value HttpClientFactory#REQUEST_TIMER_NAME} timer shows which third-party API is slow, and with which status
/// each API responds. The {@value HttpClientFactory#CALL_COUNTER_NAME} counter shows which third-party API is failing.
///
/// Each OkHttp call is recorded once in both meters, for the call's final response: a redirect that the client follows, or a challenge to which an
/// [Authenticator] responds, is part of the call. A call is recorded at the first of these events:
/// - the call fails with an [IOException], as a call that times out or is cancelled does;
/// - on a streaming client, the headers of the final response arrive;
/// - on any other client, the reader of the final response reaches the end of the [ResponseBody], fails to read the [ResponseBody], or closes it.
///
/// A call that is already cancelled when the headers arrive, or when the reader closes the [ResponseBody], is recorded as a call that failed with an
/// [IOException].
///
/// Three kinds of call are not recorded:
/// - a call that is cancelled, by [RestClients#shutdownNow] or by a timeout, after the shutdown of the client has begun and before any of these events;
/// - a call that ends with an exception other than an [IOException], which is a bug in the application and not a failure of the service;
/// - a call whose [ResponseBody] is neither read to the end nor closed.
///
/// The timer measures a call from the sending of the call's first request, or from the start of the call if no request is sent. The time taken to open the
/// connection of the first request is therefore not counted, unless the call fails before that request is sent. The timer's tags are:
/// - {@value HttpClientFactory#SERVICE_TAG}: the `service` with which the client was created;
/// - {@value HttpClientFactory#STATUS_TAG}: the status code of the final response from 100 to 599, or {@value #OTHER_STATUS} for any other code. The tag is
///   {@value #IO_ERROR_STATUS} when the call is recorded as one that failed with an [IOException];
/// - the tags of the request's [HttpRequestMetricTags], if the request carries any.
///
/// The counter's tags are {@value HttpClientFactory#SERVICE_TAG} and {@value HttpClientFactory#OUTCOME_TAG}, the [CallOutcome] of the call. The counter of
/// every outcome is registered when the client is created. Each series therefore exists at zero before the client's first call. Prometheus' `increase()`
/// does not count the calls made before Prometheus' first scrape, because the first sample already includes those calls.
final class HttpClientMetrics {
    @VisibleForTesting
    static final String IO_ERROR_STATUS = "io_error";
    @VisibleForTesting
    static final String OTHER_STATUS = "other";

    private final MeterRegistry meterRegistry;
    // Approved concurrency: the calls of every client built with this HttpClientMetrics look up timers here concurrently. A lookup runs on an OkHttp
    // dispatcher thread, or on the caller's thread for Call.execute.
    private final ConcurrentMap<TimerKey, Timer> timersByKey = new ConcurrentHashMap<>();

    public HttpClientMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = checkNotNull(meterRegistry);
    }

    /// Registers the call counters of `service`, and creates a client that records its calls.
    ///
    /// @param client    the client whose configuration, dispatcher and connection pool the created client has
    /// @param service   the value of the {@value HttpClientFactory#SERVICE_TAG} tag
    /// @param streaming `true` if the client's responses are long-lived streams, so that a call is recorded when the headers of the final response arrive
    public OkHttpClient createRecordingClient(OkHttpClient client, String service, boolean streaming) {
        OkHttpClient.Builder builder = client.newBuilder();
        // Added first, so that a call which a later interceptor retries is recorded once, for the call's final response.
        builder.interceptors().addFirst(new RecordingInterceptor(service, streaming, createCallCounters(service), client.dispatcher()));
        return builder.addNetworkInterceptor(HttpClientMetrics::restartTimerOnFirstRequestAndProceed).build();
    }

    private Map<CallOutcome, Counter> createCallCounters(String service) {
        return Stream.of(CallOutcome.values())
                     .collect(Maps.<CallOutcome, CallOutcome, Counter>toImmutableEnumMap(identity(),
                                                                                         outcome -> createCallCounter(service, outcome)));
    }

    private Counter createCallCounter(String service, CallOutcome outcome) {
        return meterRegistry.counter(HttpClientFactory.CALL_COUNTER_NAME,
                                     HttpClientFactory.SERVICE_TAG,
                                     service,
                                     HttpClientFactory.OUTCOME_TAG,
                                     outcome.tagValue());
    }

    private static Response restartTimerOnFirstRequestAndProceed(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        RecordingInterceptor.CallRecording recording = request.tag(RecordingInterceptor.CallRecording.class);
        // The recording is null when an Authenticator responds to a challenge with a new request that does not copy the tags of the challenged request. The
        // call's first request always carries the recording.
        if (recording != null) {
            recording.restartTimerOnFirstRequest();
        }
        return chain.proceed(request);
    }

    @VisibleForTesting
    enum CallOutcome {
        SUCCESS(HttpClientFactory.SUCCESS_OUTCOME),
        ROUTINE(HttpClientFactory.ROUTINE_OUTCOME),
        FAILURE(HttpClientFactory.FAILURE_OUTCOME);

        private final String tagValue;

        CallOutcome(String tagValue) {
            this.tagValue = checkNotNull(tagValue);
        }

        String tagValue() {
            return tagValue;
        }
    }

    /// An application interceptor that records each call of one client.
    private final class RecordingInterceptor implements Interceptor {
        private final String service;
        private final boolean streaming;
        private final Map<CallOutcome, Counter> callCountersByOutcome;
        private final Dispatcher dispatcher;

        RecordingInterceptor(String service, boolean streaming, Map<CallOutcome, Counter> callCountersByOutcome, Dispatcher dispatcher) {
            this.service = checkNotNull(service);
            this.streaming = streaming;
            this.callCountersByOutcome = checkNotNull(callCountersByOutcome);
            this.dispatcher = checkNotNull(dispatcher);
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            var recording = new CallRecording(chain.call());
            Response response;
            try {
                response = chain.proceed(chain.request().newBuilder().tag(CallRecording.class, recording).build());
            } catch (IOException e) {
                recording.recordFailure();
                throw e;
            }
            int code = response.code();
            if (streaming) {
                recording.recordResponseOrCancellation(code);
                return response;
            }
            ResponseBody body = response.body();
            return response.newBuilder()
                           .body(ResponseBody.create(Okio.buffer(new RecordingSource(body.source(), recording, code)),
                                                     body.contentType(),
                                                     body.contentLength()))
                           .build();
        }

        /// The recording of one call in both meters. One thread at a time uses an instance: the thread that runs the call, then the reader of the
        /// response's body.
        private final class CallRecording {
            private final Call call;
            private Timer.Sample sample = Timer.start(meterRegistry);
            private boolean requestStarted;
            /// Whether a later event of the call must record nothing.
            private boolean ended;

            CallRecording(Call call) {
                this.call = checkNotNull(call);
            }

            /// Restarts the measured time if this is the call's first request. A request that follows a redirect or a challenge leaves the time running.
            void restartTimerOnFirstRequest() {
                if (!requestStarted) {
                    requestStarted = true;
                    sample = Timer.start(meterRegistry);
                }
            }

            /// Records a response with status `code` as [#recordResponse(int)] does, or a failure as [#recordFailure()] does if the call is cancelled.
            void recordResponseOrCancellation(int code) {
                // OkHttp fails a call that is cancelled while the interceptors run, and closes the response's body before it throws the IOException.
                if (call.isCanceled()) {
                    recordFailure();
                } else {
                    recordResponse(code);
                }
            }

            /// Records a response with status `code`, unless an earlier event of the call ended the recording.
            void recordResponse(int code) {
                if (!ended) {
                    record(HttpStatuses.isValid(code) ? Integer.toString(code) : OTHER_STATUS, outcome(code));
                }
            }

            private CallOutcome outcome(int code) {
                if (HttpStatuses.isSuccess(code)) {
                    return CallOutcome.SUCCESS;
                }
                RoutineHttpStatuses routineStatuses = call.request().tag(RoutineHttpStatuses.class);
                return routineStatuses != null && routineStatuses.contains(code) ? CallOutcome.ROUTINE : CallOutcome.FAILURE;
            }

            /// Records a failure with status {@value HttpClientMetrics#IO_ERROR_STATUS}, unless an earlier event of the call ended the recording. If the
            /// call is cancelled and the shutdown of the client has begun, records nothing, either now or at a later event of the call.
            void recordFailure() {
                if (!ended) {
                    // RestClients.shutdownNow shuts the dispatcher's executor down and then cancels the calls. A call that times out while
                    // RestClients.shutdown waits is also cancelled after the executor has been shut down. This check cannot tell the two cases apart, so
                    // neither call is recorded.
                    if (call.isCanceled() && dispatcher.executorService().isShutdown()) {
                        // The reader closes the body after the failed read, and that close must not record the call.
                        ended = true;
                    } else {
                        record(IO_ERROR_STATUS, CallOutcome.FAILURE);
                    }
                }
            }

            private void record(String status, CallOutcome outcome) {
                ended = true;
                var key = new TimerKey(service, status, call.request().tag(HttpRequestMetricTags.class));
                sample.stop(timersByKey.computeIfAbsent(key, this::createTimer));
                callCountersByOutcome.get(outcome).increment();
            }

            private Timer createTimer(TimerKey key) {
                Tags tags = Tags.of(HttpClientFactory.SERVICE_TAG, key.service(), HttpClientFactory.STATUS_TAG, key.status());
                HttpRequestMetricTags requestTags = key.requestTags();
                return Timer.builder(HttpClientFactory.REQUEST_TIMER_NAME)
                            .tags(requestTags == null ? tags : tags.and(requestTags.micrometerTags()))
                            .publishPercentileHistogram()
                            .register(meterRegistry);
            }
        }
    }

    /// The source of a response's body, which records the call when the body ends, fails to be read or is closed.
    private static final class RecordingSource extends ForwardingSource {
        private final RecordingInterceptor.CallRecording recording;
        private final int code;

        RecordingSource(Source delegate, RecordingInterceptor.CallRecording recording, int code) {
            super(delegate);
            this.recording = checkNotNull(recording);
            this.code = code;
        }

        @Override
        public long read(Buffer sink, long byteCount) throws IOException {
            long readByteCount;
            try {
                readByteCount = super.read(sink, byteCount);
            } catch (IOException e) {
                recording.recordFailure();
                throw e;
            }
            if (readByteCount == -1) {
                recording.recordResponse(code);
            }
            return readByteCount;
        }

        @Override
        public void close() throws IOException {
            // Recorded first, because closing an unread body may spend time discarding the rest of the body.
            recording.recordResponseOrCancellation(code);
            super.close();
        }
    }

    /// @param service     the value of the {@value HttpClientFactory#SERVICE_TAG} tag
    /// @param status      the value of the {@value HttpClientFactory#STATUS_TAG} tag
    /// @param requestTags the request's tags, or `null` when the request carries no [HttpRequestMetricTags]
    private record TimerKey(String service, String status, @Nullable HttpRequestMetricTags requestTags) {
        TimerKey {
            checkNotNull(service);
            checkNotNull(status);
        }
    }
}
