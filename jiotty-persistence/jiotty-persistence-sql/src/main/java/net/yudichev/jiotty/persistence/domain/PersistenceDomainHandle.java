package net.yudichev.jiotty.persistence.domain;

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
}
