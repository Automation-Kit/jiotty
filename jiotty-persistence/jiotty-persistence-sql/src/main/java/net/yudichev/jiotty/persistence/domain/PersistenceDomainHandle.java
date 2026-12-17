package net.yudichev.jiotty.persistence.domain;

import net.yudichev.jiotty.persistence.db.SqlFailures;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainService.ReadyStep;

import java.sql.Connection;
import java.sql.SQLException;

/// A source of connections from a [PersistenceDomainService]'s pool for one [PersistenceDomain]. A handle is one of two kinds:
/// - A handle from [PersistenceDomainService#ensureDomainReady(PersistenceDomainConfig, ReadyStep)] returns connections once the domain's schema step has
///   succeeded. Its [#getConnection()] must be called on the executor on which the service runs schema steps, in a task queued after
///   [PersistenceDomainService#ensureDomainReady(PersistenceDomainConfig, ReadyStep)] returned.
/// - A handle from [PersistenceDomainService#createHandleWithoutSchemaStep(PersistenceDomain)] returns connections once the service's pool exists. Its
///   [#getConnection()] may be called on any thread.
public interface PersistenceDomainHandle {
    /// @return a connection from the pool, which the caller closes
    /// @throws PersistenceDomainUnavailableException in any of these cases:
    /// - this handle is from [PersistenceDomainService#ensureDomainReady(PersistenceDomainConfig, ReadyStep)], and the domain's schema step has not run,
    ///   the step failed, or creating the service's pool failed;
    /// - this handle is from [PersistenceDomainService#createHandleWithoutSchemaStep(PersistenceDomain)], and the service's pool has not been created
    ///   yet, or creating the pool failed.
    /// @throws SQLException                          if the pool cannot supply a connection
    Connection getConnection() throws SQLException;

    /// Keeps the database's error message, which can quote a row, out of the failure that a caller reports or throws.
    ///
    /// @param failure a failure of [#getConnection()], or of work on a connection that [#getConnection()] returned
    /// @return the exception to report or throw in place of `failure`, which never carries the database's error message. It is one of:
    /// - `failure` itself, when `failure` is a [PersistenceDomainUnavailableException], whose message is fixed text that jiotty sets. The cause of a
    ///   [PersistenceDomainUnavailableException] is either the failure to create the pool, or a failure of the domain's schema step from which
    ///   [PersistenceDomainService] has removed the database's message.
    /// - otherwise, the result of [SqlFailures#withoutDatabaseMessage]: a failure whose message is `SQLState ` followed by the SQL state of `failure`,
    ///   with the stack trace of `failure` and no cause
    static Exception toReportableFailure(SQLException failure) {
        return failure instanceof PersistenceDomainUnavailableException ? failure : SqlFailures.withoutDatabaseMessage(failure);
    }
}
