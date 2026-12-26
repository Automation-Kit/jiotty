package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.collect.Maps;
import net.yudichev.jiotty.common.rest.HttpRequestMetricTags;

import java.util.Map;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.function.Function.identity;

/// The Octopus API call that an HTTP request, or a call of the connector's API, belongs to.
///
/// @param call   the API called
/// @param window the length of the time range that the call requests
record OctopusRequestTag(OctopusCall call, RangeBucket window) {
    /// One instance for each combination of [OctopusCall] and [RangeBucket], created once because [HttpRequestMetricTags#of] checks its arguments each time.
    private static final Map<OctopusCall, Map<RangeBucket, HttpRequestMetricTags>> HTTP_METRIC_TAGS_BY_WINDOW_BY_CALL =
            Stream.of(OctopusCall.values())
                  .collect(Maps.<OctopusCall, OctopusCall, Map<RangeBucket, HttpRequestMetricTags>>toImmutableEnumMap(identity(),
                                                                                                                      OctopusRequestTag::createTagsByWindow));

    OctopusRequestTag {
        checkNotNull(call);
        checkNotNull(window);
    }

    private static Map<RangeBucket, HttpRequestMetricTags> createTagsByWindow(OctopusCall call) {
        return Stream.of(RangeBucket.values())
                     .collect(Maps.<RangeBucket, RangeBucket, HttpRequestMetricTags>toImmutableEnumMap(identity(),
                                                                                                       window -> HttpRequestMetricTags.of(call, window)));
    }

    /// @return the tags that an HTTP request of this call adds to the timer of the client that sends the request
    public HttpRequestMetricTags httpMetricTags() {
        return HTTP_METRIC_TAGS_BY_WINDOW_BY_CALL.get(call).get(window);
    }
}
