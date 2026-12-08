package net.yudichev.jiotty.connector.octopusenergy;

import static com.google.common.base.Preconditions.checkNotNull;

/// The Octopus API call that an HTTP request, or a call of the connector's API, belongs to.
///
/// @param call   the API called
/// @param window the length of the time range that the call requests
record OctopusRequestTag(OctopusCall call, RangeBucket window) {
    OctopusRequestTag {
        checkNotNull(call);
        checkNotNull(window);
    }
}
