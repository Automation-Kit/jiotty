package net.yudichev.jiotty.persistence.recording;

import com.google.common.annotations.VisibleForTesting;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import net.yudichev.jiotty.adminalerts.AdminAlertService;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.lang.ThrowingConsumer;
import net.yudichev.jiotty.persistence.db.SqlFailures;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainConfig;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainHandle;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainMigrator;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainService;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainUnavailableException;
import net.yudichev.jiotty.persistence.recording.RecordingModule.PsqlExecutor;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static java.util.stream.Collectors.joining;
import static net.yudichev.jiotty.adminalerts.AdminAlertSeverity.WARNING;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessageFormattable;
import static net.yudichev.jiotty.persistence.recording.RecordingModule.Dependency;

// LoggingSimilarMessage — every SQL-execution helper logs the resolved statement with the same "Executing {}" debug line by convention
@SuppressWarnings({"JDBCPrepareStatementWithNonConstantString", "JDBCExecuteWithNonConstantString", "LoggingSimilarMessage"})
class PostgresqlDestinationImpl implements PostgresqlDestination {
    private static final Logger logger = LogManager.getLogger(PostgresqlDestinationImpl.class);

    /// The start of the title of the alert that a failed insert raises. The title ends with the recorded type's ID.
    @VisibleForTesting
    static final String INSERT_FAILURE_TITLE_PREFIX = "Failed recording data for ";
    /// The start of the message with which a query fails, and of the title of the alert that a failed query raises. Both end with the queried type's ID.
    @VisibleForTesting
    static final String QUERY_FAILURE_TITLE_PREFIX = "Failed reading recorded data for ";

    private final Provider<SchedulingExecutor> executorProvider;
    private final Calendar calendar;
    private final PersistenceDomainService persistenceDomainService;
    private final AdminAlertService alertService;
    private SchedulingExecutor executor;

    @Inject
    public PostgresqlDestinationImpl(@PsqlExecutor Provider<SchedulingExecutor> executorProvider,
                                     PersistenceDomainService persistenceDomainService,
                                     @Dependency AdminAlertService alertService) {
        this.executorProvider = checkNotNull(executorProvider);
        this.persistenceDomainService = checkNotNull(persistenceDomainService);
        this.alertService = checkNotNull(alertService);
        calendar = utcCalendar();
    }

    private static Calendar utcCalendar() {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeZone(TimeZone.getTimeZone(ZoneOffset.UTC));
        return calendar;
    }

    @Override
    public void initialise() {
        executor = executorProvider.get();
    }

    @Override
    public void close() {
    }

    @Override
    public <R> Recorder<R> createRecorder(Config<R> destinationConfig, Optional<String> userId) {
        var psqlConfig = (PsqlConfig<R>) destinationConfig;
        var recorder = new RecorderImpl<>(psqlConfig, userId.orElse(null));
        // On this thread, before the recorder is handed out, so that the domain's schema step is queued ahead of every record.
        recorder.ensureDomainReady();
        return recorder;
    }

    @Override
    public <R> Reader createReader(Config<R> destinationConfig, Optional<String> userId) {
        return new ReaderImpl<>((PsqlConfig<R>) destinationConfig, userId.orElse(null));
    }

    @Override
    public <R> Deleter createDeleter(Config<R> destinationConfig, Optional<String> userId) {
        return new DeleterImpl<>((PsqlConfig<R>) destinationConfig, userId.orElse(null));
    }

    private static class SqlBase<R> {
        /// Rows fetched per server round-trip when streaming a query result. Bounds client memory: with a positive fetch size (and autoCommit off) pgjdbc
        /// streams the result set in batches of this many rows instead of buffering the whole thing — see [#doQuery].
        protected static final int STREAM_FETCH_SIZE = 1000;
        protected static final String TIMESTAMP_COL_NAME = "timestamp";
        protected static final String USER_ID_COL_NAME = "user_id";
        protected static final Pattern TABLE_NAME_PATTERN = Pattern.compile("%TABLE_NAME%");
        protected static final Pattern TIMESTAMP_PATTERN = Pattern.compile("%TIMESTAMP%");
        protected static final Pattern USER_ID_CONDITION_PATTERN = Pattern.compile("%USER_CONDITION%");
        protected final PsqlConfig<R> config;
        protected final String typeName;
        protected final String tableName;
        protected final @Nullable String userId;

        protected SqlBase(PsqlConfig<R> config, @Nullable String userId) {
            this.config = checkNotNull(config);
            this.userId = userId;
            typeName = config.typeId();
            tableName = config.tableName();
        }

        /// Resolves a SQL template for `userId`, substituting `%TABLE_NAME%` with the recorder table, `%TIMESTAMP%` with the timestamp column, and
        /// `%USER_CONDITION%` with the predicate selecting that user's rows (or the NULL-user rows when no user is given).
        protected final String resolveSql(String template) {
            var sql = TABLE_NAME_PATTERN.matcher(template).replaceAll(tableName);
            sql = TIMESTAMP_PATTERN.matcher(sql).replaceAll(TIMESTAMP_COL_NAME);
            return USER_ID_CONDITION_PATTERN.matcher(sql).replaceAll(USER_ID_COL_NAME + (userId == null ? " IS NULL" : "='" + userId + '\''));
        }

        protected static void execute(Connection connection, String sql) throws SQLException {
            try (var statement = connection.createStatement()) {
                logger.debug("Executing {}", sql);
                statement.execute(sql);
            }
        }

        protected static void doQuery(Connection connection,
                                      String sql,
                                      ThrowingConsumer<PreparedStatement, SQLException> paramSetter,
                                      ThrowingConsumer<ResultSet, SQLException> resultMapper) throws SQLException {
            boolean originalAutoCommit = connection.getAutoCommit();
            // pgjdbc streams a result set in STREAM_FETCH_SIZE-row batches only when autoCommit is off and a positive fetch size is set; otherwise it
            // buffers the entire result client-side. The query is read-only — we commit purely to close the server-side cursor — and always restore
            // autoCommit so the pooled connection returns to its prior mode.
            connection.setAutoCommit(false);
            try (PreparedStatement stmt = connection.prepareStatement(sql)) {
                stmt.setFetchSize(STREAM_FETCH_SIZE);
                paramSetter.accept(stmt);
                logger.debug("Executing {}", sql);
                try (var resultSet = stmt.executeQuery()) {
                    resultMapper.accept(resultSet);
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        }
    }

    private class RecorderImpl<R> extends SqlBase<R> implements Recorder<R> {
        private final String creatTableSql;
        private final String insertSql;

        /// Set by [#ensureDomainReady()] before the recorder is handed out.
        private PersistenceDomainHandle domainHandle;
        private R lastRecorded;
        /// Key of the alert covering the current run of insert failures, `null` while inserts are working — so a run of them is one alert, and a later
        /// success resolves it. Confined to the recording executor alongside [#lastRecorded].
        private @Nullable String insertFailureAlertKey;

        public RecorderImpl(PsqlConfig<R> config, @Nullable String userId) {
            super(config, userId);
            String columnNames = USER_ID_COL_NAME + ", " + TIMESTAMP_COL_NAME + ", " + this.config.columns().stream().map(Column::name).collect(joining(", "));
            String insertPlaceholders = this.config.columns().stream().map(Column::valuePlaceholder).collect(joining(", "));
            String columnsWithTypes = this.config.columns()
                                                 .stream()
                                                 .map(column -> column.name() + ' ' + column.sqlType() + (column.nullable() ? "" : " NOT NULL"))
                                                 .collect(joining(", "));
            creatTableSql = "CREATE TABLE IF NOT EXISTS " + tableName +
                            " (id serial, " + USER_ID_COL_NAME + " text, " + TIMESTAMP_COL_NAME + " timestamptz, " + columnsWithTypes + ");";
            insertSql = "INSERT INTO " + tableName + " (" + columnNames + ") VALUES (?, ?, " + insertPlaceholders + ");";
        }

        /// Queues the domain's schema step, extended to add the table of this recorder and, on a freshly initialised domain, to run the post-init
        /// statements in the same transaction; a failure of any of them panics the application. The step runs before any record made after this returns, as
        /// [RecordingModule] gives [PersistenceDomainService] the executor of [#record(Instant, Object)].
        public void ensureDomainReady() {
            domainHandle = persistenceDomainService.ensureDomainReady(withTableNamePlaceholders(config.domainConfig()), (connection, freshlyInitialised) -> {
                execute(connection, creatTableSql);
                if (freshlyInitialised) {
                    for (String sql : replaceTableNamePlaceholders(config.postInitStatements())) {
                        execute(connection, sql);
                    }
                }
            });
        }

        private PersistenceDomainConfig withTableNamePlaceholders(PersistenceDomainConfig base) {
            var initStatements = replaceTableNamePlaceholders(base.initStatements());
            PersistenceDomainMigrator migrator = toVersion -> replaceTableNamePlaceholders(base.migrator().getMigrationStatements(toVersion));
            return new PersistenceDomainConfig(base.domain(), base.schemaVersion(), initStatements, migrator);
        }

        private List<String> replaceTableNamePlaceholders(List<String> statements) {
            return statements.stream()
                             .map(sql -> TABLE_NAME_PATTERN.matcher(sql).replaceAll(tableName))
                             .collect(toImmutableList());
        }

        @Override
        public void record(DestinationType destinationType, Instant timestamp, R recordable) {
            if (destinationType == config.destinationType()) {
                record(timestamp, recordable);
            }
        }

        @Override
        public void record(Instant timestamp, R recordable) {
            executor.execute("record", () -> {
                if (!Objects.equals(lastRecorded, recordable)) {
                    try (var connection = domainHandle.getConnection()) {
                        doUpdate(connection, insertSql, 1,
                                 stmt -> {
                                     int colIdx = 1;
                                     stmt.setString(colIdx++, userId);
                                     stmt.setTimestamp(colIdx++, Timestamp.from(timestamp), calendar);
                                     for (int i = 0; i < config.columns().size(); i++) {
                                         Column<R, ?> col = config.columns().get(i);
                                         col.stmtColValueSetter().set(new InsertStmtColValueSetter.Input<>(recordable, calendar, connection, stmt, colIdx++));
                                     }
                                 });
                        lastRecorded = recordable;
                        if (insertFailureAlertKey != null) {
                            // This insert is proof the condition the alert describes is over, which is what permits an application-driven resolve.
                            alertService.resolve(insertFailureAlertKey, "recording succeeded");
                            insertFailureAlertKey = null;
                        }
                    } catch (PersistenceDomainUnavailableException e) {
                        // Logged at DEBUG, with no admin alert. Either [PersistenceDomainService] has panicked the application over the failed schema step
                        // or the failure to create its pool, and the application's panic handler reports that, or the service stopped before the step ran.
                        if (logger.isDebugEnabled()) {
                            logger.debug("Domain unavailable, not recording {}: {}", typeName, humanReadableMessageFormattable(e));
                        }
                    } catch (SQLException e) {
                        // The alert is raised on every failure, so that a SQLState that changes during a run of insert failures reaches an operator as its
                        // own event.
                        String key = alertService.raise(WARNING, INSERT_FAILURE_TITLE_PREFIX + typeName, logger, SqlFailures.withoutDatabaseMessage(e));
                        if (insertFailureAlertKey == null) {
                            insertFailureAlertKey = key;
                        }
                    }
                }
            });
        }

        private static void doUpdate(Connection connection,
                                     String sql,
                                     int expectedRowsUpdated,
                                     ThrowingConsumer<PreparedStatement, SQLException> paramSetter) throws SQLException {
            try (PreparedStatement stmt = connection.prepareStatement(sql)) {
                paramSetter.accept(stmt);
                logger.debug("Executing {}", sql);
                var rows = stmt.executeUpdate();
                checkState(rows == expectedRowsUpdated, "rows updated expected %s but was %s in %s", expectedRowsUpdated, rows, sql);
            }
        }
    }

    private class ReaderImpl<R> extends SqlBase<R> implements Reader {
        private final PersistenceDomainHandle domainHandle;
        private final String queryFailureTitle;

        public ReaderImpl(PsqlConfig<R> config, @Nullable String userId) {
            super(config, userId);
            queryFailureTitle = QUERY_FAILURE_TITLE_PREFIX + typeName;
            // A reader can be asked for a type that has never been recorded.
            domainHandle = persistenceDomainService.createHandleWithoutSchemaStep(config.domainConfig().domain());
        }

        @Override
        public CompletableFuture<Void> query(String queryTemplate,
                                             QueryStmtParamValueSetter paramValueSetter,
                                             ThrowingConsumer<? super QueryResultRow, ? extends SQLException> rowHandler) {
            return query(executor, queryTemplate, paramValueSetter, rowHandler);
        }

        @Override
        public CompletableFuture<Void> query(Executor queryExecutor,
                                             String queryTemplate,
                                             QueryStmtParamValueSetter paramValueSetter,
                                             ThrowingConsumer<? super QueryResultRow, ? extends SQLException> rowHandler) {
            return CompletableFuture.runAsync(() -> {
                // The shared `calendar` is safe to reuse only when the query runs on the recording executor, where it is already confined alongside the
                // recorder. On any other executor the recorder keeps mutating it concurrently and java.util.Calendar is not thread-safe, so use a fresh one.
                Calendar queryCalendar = queryExecutor == executor ? calendar : utcCalendar();
                var sql = resolveSql(queryTemplate);
                try (var connection = domainHandle.getConnection()) {
                    doQuery(connection,
                            sql,
                            ps -> paramValueSetter.set(new Reader.QueryStmtParamValueSetter.Input(queryCalendar, connection, ps)),
                            rs -> {
                                while (rs.next()) {
                                    rowHandler.accept(new Reader.QueryResultRow(queryCalendar, connection, rs,
                                                                                () -> rs.getTimestamp(1, queryCalendar).toInstant()));
                                }
                            });
                } catch (PersistenceDomainUnavailableException e) {
                    // Fails the future, so that a caller can tell an unavailable pool from an empty result. Raises no admin alert: the pool has not been
                    // created yet, or it could not be created and [PersistenceDomainService] has panicked the application, whose panic handler reports that.
                    throw new RuntimeException(queryFailureTitle, e);
                } catch (SQLException e) {
                    // Raises an admin alert and fails the future, so that a caller can tell a failed read from a complete result.
                    logger.debug("Query that failed: {}", sql);
                    RuntimeException failure = SqlFailures.withoutDatabaseMessage(e);
                    alertService.raise(WARNING, queryFailureTitle, logger, failure);
                    throw new RuntimeException(queryFailureTitle, failure);
                }
            }, queryExecutor);
        }
    }

    private class DeleterImpl<R> extends SqlBase<R> implements Deleter {
        private final PersistenceDomainHandle domainHandle;

        DeleterImpl(PsqlConfig<R> config, @Nullable String userId) {
            super(config, userId);
            // A deleter can be asked for a type that has never been recorded.
            domainHandle = persistenceDomainService.createHandleWithoutSchemaStep(config.domainConfig().domain());
        }

        @Override
        public CompletableFuture<Integer> delete(String deleteTemplate) {
            return executor.submit(() -> {
                var sql = resolveSql(deleteTemplate);
                try (var connection = domainHandle.getConnection();
                     var statement = connection.createStatement()) {
                    logger.debug("Executing {}", sql);
                    return statement.executeUpdate(sql);
                } catch (SQLException e) {
                    // undefined_table: nothing was ever recorded for this type, so there is nothing to delete
                    if ("42P01".equals(e.getSQLState())) {
                        logger.debug("Table {} does not exist; nothing to delete", tableName);
                        return 0;
                    }
                    throw new RuntimeException("Failed deleting recorded data from " + tableName, PersistenceDomainHandle.connectionWorkFailureCause(e));
                }
            });
        }
    }
}