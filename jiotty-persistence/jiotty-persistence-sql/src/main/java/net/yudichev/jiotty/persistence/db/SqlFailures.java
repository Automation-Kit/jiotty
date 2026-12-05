package net.yudichev.jiotty.persistence.db;

import java.sql.SQLException;

import static net.yudichev.jiotty.common.lang.MoreThrowables.withoutCause;

/// A utility for describing a failed database operation. The message of a database error can quote the values of a row that the operation read or wrote,
/// and those values can be a person's data.
public final class SqlFailures {
    private SqlFailures() {
    }

    /// @return a failure that:
    /// - has the message `SQLState ` followed by the SQL state of `sqlFailure`
    /// - has the stack trace of `sqlFailure`
    /// - has no cause
    public static RuntimeException withoutDatabaseMessage(SQLException sqlFailure) {
        return withoutCause(sqlFailure, "SQLState " + sqlFailure.getSQLState());
    }
}
