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

    /// @param failure a failure of [#getConnection()], or of work on a connection that it returned from that method
    /// @return the cause for the failure that the caller raises in place of `failure`. The cause carries no message of the database. It is one of:
    /// - `failure` itself, when it is a [PersistenceDomainUnavailableException]. jiotty writes the message of that exception. Its cause is either the
    ///   failure to create the pool, or a failure of the domain's schema step from which [PersistenceDomainService] has removed the database's message.
    /// - otherwise, the result of [SqlFailures#withoutDatabaseMessage]: a failure whose message is `SQLState ` followed by the SQL state of `failure`,
    ///   with the stack trace of `failure` and no cause
    static Exception connectionWorkFailureCause(SQLException failure) {
        return failure instanceof PersistenceDomainUnavailableException ? failure : SqlFailures.withoutDatabaseMessage(failure);
    }
}
