package net.yudichev.jiotty.persistence.domain;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class PersistenceDomainHandleTest {
    @Test
    void connectionWorkFailureCause_leavesTheDatabaseMessageOutOfADatabaseFailure() {
        var sqlFailure = new SQLException("Failing row contains (u-row-7f3a, null).", "23502");

        Exception cause = PersistenceDomainHandle.connectionWorkFailureCause(sqlFailure);

        assertThat(cause).hasMessage("SQLState 23502").hasNoCause();
        assertThat(cause.getStackTrace()).containsExactly(sqlFailure.getStackTrace());
    }

    @Test
    void connectionWorkFailureCause_returnsAnUnavailableDomainFailureItself() {
        var domainFailure = new IllegalStateException("schema version 99 is newer than 1");
        var unavailable = new PersistenceDomainUnavailableException("Persistence domain sample failed to initialise", domainFailure);

        Exception cause = PersistenceDomainHandle.connectionWorkFailureCause(unavailable);

        assertThat(cause).isSameAs(unavailable);
    }
}
