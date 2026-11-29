package net.yudichev.jiotty.persistence.domain;

import java.sql.Connection;
import java.sql.SQLException;

/// A service that brings [PersistenceDomain] schemas to their target versions and hands out [PersistenceDomainHandle]s, which share one connection pool.
/// The service runs every schema step on the one executor it is configured with, called this service's executor in the docs below.
public interface PersistenceDomainService {
    /// Calls [#ensureDomainReady(PersistenceDomainConfig, ReadyStep)] with [ReadyStep#NONE].
    default PersistenceDomainHandle ensureDomainReady(PersistenceDomainConfig config) {
        return ensureDomainReady(config, ReadyStep.NONE);
    }

    /// Queues the domain's schema step on this service's executor and returns the domain's handle. Must be called while this service is started: the
    /// handle from a call at any other time throws [PersistenceDomainUnavailableException] on every call of [PersistenceDomainHandle#getConnection()].
    ///
    /// The step runs in one transaction: it creates or migrates the domain's schema to its target version, then calls `readyStep`. The step may run before
    /// or after this call returns.
    ///
    /// The step runs once per domain and target version in each start of this service. A later call for the same domain and target version skips the step:
    /// its handle's [PersistenceDomainHandle#getConnection()] returns connections if the first call's step succeeded, and throws
    /// [PersistenceDomainUnavailableException] if that step failed.
    ///
    /// @return the domain's handle. Its [PersistenceDomainHandle#getConnection()] must be called on this service's executor, in a task queued after this
    ///         call returns; such a task runs after the step. That method throws [PersistenceDomainUnavailableException] until the step has succeeded, and
    ///         on every call after the step has failed.
    PersistenceDomainHandle ensureDomainReady(PersistenceDomainConfig config, ReadyStep readyStep);

    /// Creates a handle for `domain` that skips the schema step. Its [PersistenceDomainHandle#getConnection()] may be called on any thread, and returns a
    /// connection from this service's pool once the pool exists, whatever the state of the domain's schema.
    ///
    /// If the domain's schema must be created or migrated first, use [#ensureDomainReady(PersistenceDomainConfig)] instead.
    PersistenceDomainHandle createHandleWithoutSchemaStep(PersistenceDomain domain);

    /// Work that [#ensureDomainReady(PersistenceDomainConfig, ReadyStep)] adds to the end of a domain's schema step.
    interface ReadyStep {
        ReadyStep NONE = (_, _) -> {};

        /// @param connection         the step's connection, inside its transaction
        /// @param freshlyInitialised `true` when the step created the domain, `false` when it found the domain at its target version or migrated it
        void run(Connection connection, boolean freshlyInitialised) throws SQLException;
    }
}
