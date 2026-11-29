package net.yudichev.jiotty.persistence.domain;

import java.sql.SQLException;
import java.sql.SQLNonTransientException;

import static com.google.common.base.Preconditions.checkNotNull;

/// An [SQLException] that [PersistenceDomainHandle#getConnection()] throws in place of a connection, in any of these cases:
/// - the domain's schema step has not run: the step is still queued, the service was not started when the handle was obtained, or the service stopped
///   before the step ran;
/// - the domain's schema step failed;
/// - the service's pool has not been created yet;
/// - creating the service's pool failed.
// CheckedExceptionClass — an SQLException, so that a catch of SQLException around getConnection handles it
@SuppressWarnings("CheckedExceptionClass")
public final class PersistenceDomainUnavailableException extends SQLNonTransientException {
    PersistenceDomainUnavailableException(String message) {
        super(checkNotNull(message));
    }

    /// @param cause why the domain could not be made ready: the failure of its schema step, or of creating the service's pool
    PersistenceDomainUnavailableException(String message, Throwable cause) {
        super(checkNotNull(message), checkNotNull(cause));
    }
}
