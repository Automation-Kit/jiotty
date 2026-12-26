package net.yudichev.jiotty.common.rest;

import net.yudichev.jiotty.common.metrics.MetricsModule;

/// A tag that a request adds to the {@value HttpClientFactory#REQUEST_TIMER_NAME} timer of the client that sends the request.
///
/// @implSpec Only an enum may implement this interface. Every value must come from a closed set, never from the data that the request carries, which keeps
/// the number of the timer's series bounded.
public interface HttpRequestMetricTag {
    /// @implSpec The key must be the same for every constant of the enum. The key must not be {@value HttpClientFactory#SERVICE_TAG},
    /// {@value HttpClientFactory#STATUS_TAG} or {@value MetricsModule#APPLICATION_TAG}.
    String metricTagKey();

    String metricTagValue();
}
