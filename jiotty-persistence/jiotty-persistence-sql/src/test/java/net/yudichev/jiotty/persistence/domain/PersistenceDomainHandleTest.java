package net.yudichev.jiotty.persistence.domain;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class PersistenceDomainHandleTest {
    @Test
    void toReportableFailure_leavesTheDatabaseMessageOutOfADatabaseFailure() {
        var sqlFailure = new SQLException("Failing row contains (u-row-7f3a, null).", "23502");

        Exception reportableFailure = PersistenceDomainHandle.toReportableFailure(sqlFailure);

        assertThat(reportableFailure).hasMessage("SQLState 23502").hasNoCause();
        assertThat(reportableFailure.getStackTrace()).containsExactly(sqlFailure.getStackTrace());
    }

    @Test
    void toReportableFailure_returnsAnUnavailableDomainFailureItself() {
        var domainFailure = new IllegalStateException("schema version 99 is newer than 1");
        var unavailable = new PersistenceDomainUnavailableException("Persistence domain sample failed to initialise", domainFailure);

        Exception reportableFailure = PersistenceDomainHandle.toReportableFailure(unavailable);

        assertThat(reportableFailure).isSameAs(unavailable);
    }
}
