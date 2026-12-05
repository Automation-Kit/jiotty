package net.yudichev.jiotty.persistence.db;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class SqlFailuresTest {
    @Test
    void withoutDatabaseMessage_keepsTheStackTraceAndTheSqlState_andLeavesTheMessageAndTheCauseOut() {
        var sqlFailure = new SQLException("Failing row contains (u-row-7f3a, null).", "23502", new IllegalStateException("u-row-7f3a"));

        RuntimeException replacement = SqlFailures.withoutDatabaseMessage(sqlFailure);

        assertThat(replacement).hasMessage("SQLState 23502").hasNoCause();
        assertThat(replacement.getStackTrace()).containsExactly(sqlFailure.getStackTrace());
    }
}
