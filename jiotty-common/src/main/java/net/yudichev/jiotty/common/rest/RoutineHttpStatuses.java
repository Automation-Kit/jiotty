package net.yudichev.jiotty.common.rest;

import com.google.common.collect.ImmutableSet;

import java.util.Set;

import static com.google.common.base.Preconditions.checkArgument;

/// The non-2xx statuses that are an expected response to a request and not a failure of the service, such as a 401 that rejects one user's own credential. A
/// request carries an instance as the request's OkHttp tag of this class: `requestBuilder.tag(RoutineHttpStatuses.class, routineStatuses)`. The
/// {@value HttpClientFactory#CALL_COUNTER_NAME} counter then counts a response with one of these statuses as routine, and not as a failure.
///
/// @param statuses the statuses, each of which must be a valid HTTP status outside the 2xx class
public record RoutineHttpStatuses(Set<Integer> statuses) {
    /// No status is routine, so that every non-2xx response is a failure.
    public static final RoutineHttpStatuses NONE = of();

    /// @throws IllegalArgumentException if a status is a 2xx status or is not a valid HTTP status
    public RoutineHttpStatuses {
        statuses = ImmutableSet.copyOf(statuses);
        for (int status : statuses) {
            checkArgument(HttpStatuses.isValid(status) && !HttpStatuses.isSuccess(status), "a routine status must be valid and non-2xx, but is %s", status);
        }
    }

    /// Creates an instance that holds `statuses`.
    ///
    /// @throws IllegalArgumentException if a status is a 2xx status or is not a valid HTTP status
    public static RoutineHttpStatuses of(Integer... statuses) {
        return new RoutineHttpStatuses(ImmutableSet.copyOf(statuses));
    }

    /// @return `true` if a response with `status` is routine
    public boolean contains(int status) {
        return statuses.contains(status);
    }
}
