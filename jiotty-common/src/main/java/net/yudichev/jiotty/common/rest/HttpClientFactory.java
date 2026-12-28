package net.yudichev.jiotty.common.rest;

import okhttp3.OkHttpClient;

import java.io.IOException;
import java.time.Duration;
import java.util.function.Consumer;

/// A factory of the [OkHttpClient]s that call third-party APIs. When the factory has a meter registry, each client records each of its calls in two meters:
/// - the {@value #REQUEST_TIMER_NAME} timer, whose tags are the client's {@value #SERVICE_TAG}, the {@value #STATUS_TAG} of the call's final response, and
///   the tags of the request's [HttpRequestMetricTags];
/// - the {@value #CALL_COUNTER_NAME} counter, whose tags are the client's {@value #SERVICE_TAG} and the {@value #OUTCOME_TAG} of the call. A non-2xx response
///   is a failure unless the request's [RoutineHttpStatuses] contain the response's status.
///
/// A client records a call that fails with an [IOException], such as a timeout, when the call fails. The timer's status tag then shows an I/O error in place
/// of a status code, and the outcome is {@value #FAILURE_OUTCOME}. A call that receives a response is recorded once the reader of the response has read the
/// whole body or has closed the body. The caller must therefore close every response. A call that is cancelled before the call is recorded counts as a call
/// that failed with an [IOException]. The exception is a call that is cancelled once the shutdown of the client has begun, which is not recorded at all.
///
/// By default, a client follows no redirect, so that credential headers and request bodies are not forwarded to another host. The default connect, read, write
/// and call timeouts are each 60 seconds. [#newClient(String, Duration)] sets another timeout. A customiser can change any of these settings.
public interface HttpClientFactory {
    String REQUEST_TIMER_NAME = "http_client_request_seconds";
    String CALL_COUNTER_NAME = "http_client_calls_total";
    String SERVICE_TAG = "service";
    String STATUS_TAG = "status";
    String OUTCOME_TAG = "outcome";
    /// The {@value #OUTCOME_TAG} of a call that is recorded with a 2xx status.
    String SUCCESS_OUTCOME = "success";
    /// The {@value #OUTCOME_TAG} of a call that is recorded with a status in the request's [RoutineHttpStatuses].
    String ROUTINE_OUTCOME = "routine";
    /// The {@value #OUTCOME_TAG} of every other recorded call, including a call that fails with an [IOException].
    String FAILURE_OUTCOME = "failure";

    /// Creates a client with the default timeout.
    ///
    /// @param service the name of the third-party API that the client calls, which becomes the {@value #SERVICE_TAG} tag value of both meters. The name must
    ///                match `[a-z][a-z0-9_]*`, and must be a constant of the calling code, never a value taken from a request, a response or a user
    OkHttpClient newClient(String service);

    /// Creates a client whose connect, read, write and call timeouts are all `timeout`.
    ///
    /// @param service as for [#newClient(String)]
    /// @param timeout the timeout, which must be positive
    OkHttpClient newClient(String service, Duration timeout);

    /// Creates a client from a builder that has the default timeout and that `customiser` has then changed.
    ///
    /// @param service    as for [#newClient(String)]
    /// @param customiser changes the builder
    OkHttpClient newClient(String service, Consumer<? super OkHttpClient.Builder> customiser);

    /// Creates a client, as [#newClient(String, Consumer)] does, whose responses are long-lived streams, such as server-sent events. The client records a call
    /// once the headers of the call's final response have arrived, when the stream is still open.
    ///
    /// @param service    as for [#newClient(String)]
    /// @param customiser as for [#newClient(String, Consumer)]
    OkHttpClient newStreamingClient(String service, Consumer<? super OkHttpClient.Builder> customiser);
}
