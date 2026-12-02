package net.yudichev.jiotty.common.misc;

import com.fasterxml.jackson.core.JsonProcessingException;
import net.yudichev.jiotty.common.rest.HttpResponseException;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;

import static com.google.common.base.Throwables.getCausalChain;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isServerError;

/// Classifies a failed call to a shared upstream as either an outage that every caller would hit or a problem specific to the calling subject. An outage is
/// a server-side 5xx, a network error, a database that is unreachable or out of connections, or an operation that the upstream has withdrawn. A
/// subject-specific problem is rejected credentials, a request that the upstream considers invalid, or data that violates a constraint. Every component that
/// splits its failure handling along that line reads this one verdict.
///
/// The causal chain is walked outermost-first and the first classifiable element decides:
/// - [UpstreamGoneException] — a shared outage that every retry meets again.
/// - [HttpResponseException] — a shared outage when the status is a 5xx, or a 429: a throttle on the shared key/egress limits every caller at once. Any
/// other 4xx is a verdict on this specific request.
/// - a connectivity/resource [SQLException] ([SQLNonTransientConnectionException], [SQLRecoverableException], [SQLTransientException] — whose
/// [SQLTransientConnectionException] subtype is also what a pool reports when it has no connection to give) — the database is unreachable or out of
/// capacity for everyone: a shared outage. Any other [SQLException] (constraint violation, syntax, bad data) is about this caller's own query.
/// - a [JsonProcessingException] — a response arrived but could not be parsed, which is about the payload, never the network: subject-specific, although
/// Jackson's exceptions are [IOException]s.
/// - any other [IOException] — a network-level failure on the shared egress path: a shared outage.
///
/// An unclassifiable chain is subject-specific: a subject-attributed alert for a shared problem is the recoverable mistake (operators see N similar alerts),
/// whereas a shared alert for a subject-specific problem hides which subject needs attention.
public final class SharedUpstreamOutage {

    private SharedUpstreamOutage() {
    }

    /// Whether `throwable` is an outage that every caller of the upstream would hit, read off the first classifiable element of its causal chain:
    /// - an [UpstreamGoneException];
    /// - an [HttpResponseException] with a 5xx status or a 429;
    /// - a connectivity or resource [SQLException]: a [SQLNonTransientConnectionException], a [SQLRecoverableException] or a [SQLTransientException];
    /// - an [IOException] other than a [JsonProcessingException].
    public static boolean indicatesSharedOutage(Throwable throwable) {
        return switch (classify(throwable)) {
            case TRANSIENT_SHARED, PERMANENT_SHARED -> true;
            case SUBJECT_SPECIFIC -> false;
        };
    }

    /// Whether `throwable` is an outage that every caller of the upstream would hit and that can clear before a later attempt: as
    /// [#indicatesSharedOutage], except that an [UpstreamGoneException] is not.
    public static boolean indicatesTransientSharedOutage(Throwable throwable) {
        return switch (classify(throwable)) {
            case TRANSIENT_SHARED -> true;
            case PERMANENT_SHARED, SUBJECT_SPECIFIC -> false;
        };
    }

    private static Verdict classify(Throwable throwable) {
        for (Throwable cause : getCausalChain(throwable)) {
            switch (cause) {
                case UpstreamGoneException _ -> {
                    return Verdict.PERMANENT_SHARED;
                }
                case HttpResponseException httpResponseException -> {
                    int statusCode = httpResponseException.statusCode();
                    return isServerError(statusCode) || statusCode == TOO_MANY_REQUESTS_429 ? Verdict.TRANSIENT_SHARED : Verdict.SUBJECT_SPECIFIC;
                }
                case JsonProcessingException _ -> {
                    return Verdict.SUBJECT_SPECIFIC;
                }
                case SQLNonTransientConnectionException _,
                     SQLRecoverableException _,
                     SQLTransientException _,
                     IOException _ -> {
                    return Verdict.TRANSIENT_SHARED;
                }
                default -> {
                    // this link carries no verdict; the next one may
                }
            }
        }
        return Verdict.SUBJECT_SPECIFIC;
    }

    private enum Verdict {
        TRANSIENT_SHARED,
        PERMANENT_SHARED,
        SUBJECT_SPECIFIC
    }
}
