package net.yudichev.jiotty.persistence.domain;

import net.yudichev.jiotty.common.app.RecordingApplicationLifecycleControl;
import net.yudichev.jiotty.common.app.RecordingApplicationLifecycleControl.Panic;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.persistence.db.CloseableDataSource;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.test.EmbeddedPostgresExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.persistence.domain.PersistenceDomainConfig.DOMAIN_PREFIX_PLACEHOLDER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PersistenceDomainServiceImplTest {
    private static final String POOL_NAME = "test-pool";
    private static final String CREATE_SAMPLE_TABLE_SQL = "CREATE TABLE IF NOT EXISTS " + DOMAIN_PREFIX_PLACEHOLDER + "sample (id integer);";
    private static final String ADD_SAMPLE_NAME_COLUMN_SQL = "ALTER TABLE " + DOMAIN_PREFIX_PLACEHOLDER + "sample ADD COLUMN name text;";
    private static final String DELETE_META_ROW_SQL = "DELETE FROM " + PersistenceDomainServiceImpl.META_TABLE + " WHERE domain_name='%DOMAIN%';";
    private static final String SELECT_COLUMN_EXISTS_SQL =
            "SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name=? AND column_name=?";
    /// A stored value that the message of a database error quotes.
    private static final String ROW_VALUE = "u-row-7f3a";
    /// Statements that create a table, insert two rows holding [#ROW_VALUE], and then create a unique index on the table's column. The last statement fails
    /// on a unique violation, and the detail of the error quotes [#ROW_VALUE].
    private static final List<String> DUPLICATE_ROWS_UNIQUE_INDEX_SQL =
            List.of("CREATE TABLE " + DOMAIN_PREFIX_PLACEHOLDER + "sample (name text);",
                    "INSERT INTO " + DOMAIN_PREFIX_PLACEHOLDER + "sample VALUES ('" + ROW_VALUE + "'), ('" + ROW_VALUE + "');",
                    "CREATE UNIQUE INDEX " + DOMAIN_PREFIX_PLACEHOLDER + "sample_name ON " + DOMAIN_PREFIX_PLACEHOLDER + "sample (name);");
    private static final String ROLLBACK_FAILURE_SQL_STATE = "08003";
    @RegisterExtension
    private static final EmbeddedPostgresExtension postgres = new EmbeddedPostgresExtension();

    private final ListenerBackedTaskExceptionHandlerRegistry failureRegistry = new ListenerBackedTaskExceptionHandlerRegistry();
    private final List<String> createdPoolNames = new ArrayList<>();
    private final RecordingApplicationLifecycleControl lifecycleControl = new RecordingApplicationLifecycleControl();
    private final List<Boolean> readyStepRuns = new ArrayList<>();
    private DataSource dataSource;
    private ProgrammableClock clock;
    private SchedulingExecutor executor;
    private int closedPoolCount;
    private PersistenceDomainServiceImpl service;

    @BeforeEach
    void setUp() {
        dataSource = postgres.dataSource();
        clock = new ProgrammableClock();
        executor = clock.createSingleThreadedSchedulingExecutor("persistence-domain-test");
        service = newService(postgres.dataSourceFactory());
        service.start();
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
            clock.tick();
        }
    }

    @Test
    void initialisesAndRestartsAgainstSameDatabase() {
        var domain = new PersistenceDomain("test_domain");
        var config = new PersistenceDomainConfig(domain, 1, List.of(CREATE_SAMPLE_TABLE_SQL), PersistenceDomainMigrator.FAIL_ON_MIGRATION);

        PersistenceDomainHandle handle = service.ensureDomainReady(config, this::recordReadyStep);
        clock.tick();
        assertConnects(handle);
        assertDomainState(domain);

        service.stop();
        service = newService(postgres.dataSourceFactory());
        service.start();
        PersistenceDomainHandle restartedHandle = service.ensureDomainReady(config, this::recordReadyStep);
        clock.tick();
        assertConnects(restartedHandle);
        assertDomainState(domain);
        assertThat(readyStepRuns).containsExactly(true, false);
        assertThat(panicCauses()).isEmpty();
    }

    @Test
    void startCreatesTheNamedPoolOnTheExecutorAndStopClosesItBehindQueuedTasks() {
        assertThat(createdPoolNames).as("a start does no pool I/O on the starting thread").isEmpty();
        PersistenceDomainHandle handle = service.ensureDomainReady(sampleConfig("close_domain", 1));
        clock.tick();
        assertThat(createdPoolNames).containsExactly(POOL_NAME);

        CompletableFuture<Boolean> connectionCheckBeforeStop = executor.submit(() -> connects(handle));
        service.stop();
        clock.tick();

        assertThat(connectionCheckBeforeStop).succeedsWithin(Duration.ZERO).isEqualTo(true);
        assertThat(closedPoolCount).isOne();
        service = null;
    }

    @Test
    void migratesForwardAndRejectsDowngrade() {
        var domain = new PersistenceDomain("migration_domain");
        var v1Config = new PersistenceDomainConfig(domain, 1, List.of(CREATE_SAMPLE_TABLE_SQL), PersistenceDomainMigrator.FAIL_ON_MIGRATION);
        var v2Config = new PersistenceDomainConfig(domain,
                                                   2,
                                                   List.of(CREATE_SAMPLE_TABLE_SQL),
                                                   toVersion -> toVersion == 2 ? List.of(ADD_SAMPLE_NAME_COLUMN_SQL) : List.of());

        PersistenceDomainHandle v1Handle = service.ensureDomainReady(v1Config, this::recordReadyStep);
        clock.tick();
        assertConnects(v1Handle);
        assertDomainState(domain);

        PersistenceDomainHandle v2Handle = service.ensureDomainReady(v2Config, this::recordReadyStep);
        clock.tick();
        assertConnects(v2Handle);
        assertThat(readSchemaVersion(domain.name())).isEqualTo(2);
        assertThat(columnExists(domain.prefix() + "sample", "name")).isTrue();
        assertThat(readyStepRuns).containsExactly(true, false);

        PersistenceDomainHandle downgradeHandle = service.ensureDomainReady(v1Config);
        clock.tick();
        assertRefuses(downgradeHandle, UnsupportedOperationException.class);
        assertThat(panicCauses()).singleElement().isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void failsAndPanicsWhenDomainMetaRowMissingDuringMigration() {
        var domain = new PersistenceDomain("missing_meta_domain");
        var v1Config = new PersistenceDomainConfig(domain, 1, List.of(CREATE_SAMPLE_TABLE_SQL), PersistenceDomainMigrator.FAIL_ON_MIGRATION);
        var v2Config = new PersistenceDomainConfig(domain,
                                                   2,
                                                   List.of(CREATE_SAMPLE_TABLE_SQL),
                                                   toVersion -> toVersion == 2 ? List.of(DELETE_META_ROW_SQL) : List.of());
        service.ensureDomainReady(v1Config);
        clock.tick();

        PersistenceDomainHandle handle = service.ensureDomainReady(v2Config);
        clock.tick();

        assertRefuses(handle, IllegalStateException.class);
        assertThat(panicCauses()).singleElement().isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failingReadyStepRollsTheDomainBackAndPanics() {
        var domain = new PersistenceDomain("failing_step_domain");
        var config = new PersistenceDomainConfig(domain, 1, List.of(CREATE_SAMPLE_TABLE_SQL), PersistenceDomainMigrator.FAIL_ON_MIGRATION);

        PersistenceDomainHandle handle = service.ensureDomainReady(config, (_, _) -> {
            throw new SQLException("step failed", "42P07");
        });
        clock.tick();

        assertRefuses(handle, RuntimeException.class);
        assertThat(panicCauses()).singleElement().satisfies(cause -> assertThat(cause).hasMessage("SQLState 42P07"));
        assertThat(postgres.schemaVersionStored(domain.name())).isFalse();
        assertThat(postgres.tableExists(domain.prefix() + "sample")).isFalse();
    }

    @Test
    void startOnAnotherThreadIsAnsweredWhileASchemaStepRuns() {
        List<Boolean> stepRuns = new ArrayList<>();
        service.ensureDomainReady(sampleConfig("unlocked_domain", 1), (_, _) -> {
            // A second start() on another thread, made while the schema step runs, fails at once with IllegalStateException.
            var contenderOutcome = new CompletableFuture<Throwable>();
            new Thread(() -> {
                try {
                    service.start();
                    contenderOutcome.complete(null);
                } catch (RuntimeException e) {
                    contenderOutcome.complete(e);
                }
            }).start();
            assertThat(contenderOutcome).succeedsWithin(Duration.ofSeconds(10)).isInstanceOf(IllegalStateException.class);
            stepRuns.add(true);
        });

        clock.tick();

        assertThat(stepRuns).containsExactly(true);
    }

    @Test
    void laterCallForAReadyDomainRunsNoStep() {
        var config = sampleConfig("repeat_domain", 1);
        service.ensureDomainReady(config, this::recordReadyStep);
        clock.tick();

        PersistenceDomainHandle secondHandle = service.ensureDomainReady(config, this::recordReadyStep);
        clock.tick();

        assertConnects(secondHandle);
        assertThat(readyStepRuns).containsExactly(true);
    }

    @Test
    void laterCallForAFailedDomainFailsWithoutPanickingAgain() {
        var config = sampleConfig("failed_repeat_domain", 1);
        service.ensureDomainReady(config, (_, _) -> {
            throw new SQLException("step failed");
        });
        clock.tick();

        PersistenceDomainHandle secondHandle = service.ensureDomainReady(config, this::recordReadyStep);
        clock.tick();

        assertRefuses(secondHandle, RuntimeException.class);
        assertThat(readyStepRuns).isEmpty();
        assertThat(panicCauses()).hasSize(1);
    }

    /// The detail of a Postgres error can quote the values of a row that the failing schema statement reads. The cause with which the application panics has
    /// `SQLState` followed by the SQL state as its message, and the stack trace of the database error. The message of the failure of a connection request
    /// on the domain's handle contains the SQL state and not [#ROW_VALUE].
    @Test
    void schemaStatementFailureQuotingARow_isReportedByItsSqlStateAlone() {
        var config = new PersistenceDomainConfig(new PersistenceDomain("quoting_failure_domain"),
                                                 1,
                                                 DUPLICATE_ROWS_UNIQUE_INDEX_SQL,
                                                 PersistenceDomainMigrator.FAIL_ON_MIGRATION);

        PersistenceDomainHandle handle = service.ensureDomainReady(config);
        clock.tick();

        assertThat(panicCauses()).singleElement().satisfies(cause -> {
            assertThat(cause).hasMessage("SQLState 23505").hasNoCause();
            assertThat(cause.getStackTrace()).as("the stack trace of the database error").isNotEmpty();
        });
        CompletableFuture<Connection> attempt = executor.submit(handle::getConnection);
        clock.tick();
        assertThat(attempt).failsWithin(Duration.ZERO)
                           .withThrowableOfType(Exception.class)
                           .satisfies(failure -> assertThat(humanReadableMessage(failure)).contains("SQLState 23505").doesNotContain(ROW_VALUE));
    }

    /// A schema step whose rollback fails is reported with the SQL state alone, and leaves nothing of the step committed.
    @Test
    void failedRollbackOfASchemaStep_isReportedByItsSqlStateAloneAndCommitsNothing() {
        service.stop();
        clock.tick();
        service = newService(rollbackFailingDataSourceFactory());
        service.start();
        var domain = new PersistenceDomain("failed_rollback_domain");
        var config = new PersistenceDomainConfig(domain, 1, List.of(CREATE_SAMPLE_TABLE_SQL), PersistenceDomainMigrator.FAIL_ON_MIGRATION);
        List<Throwable> reportedFailures = new ArrayList<>();

        try (Closeable _ = failureRegistry.addExceptionHandler((_, failure) -> reportedFailures.add(failure))) {
            service.ensureDomainReady(config, (_, _) -> {
                throw new SQLException("step failed", "42P07");
            });
            clock.tick();
        }

        assertThat(reportedFailures).singleElement()
                                    .satisfies(failure -> assertThat(failure).hasMessage("SQLState " + ROLLBACK_FAILURE_SQL_STATE).hasNoCause());
        assertThat(postgres.schemaVersionStored(domain.name())).isFalse();
        assertThat(postgres.tableExists(domain.prefix() + "sample")).isFalse();
    }

    @Test
    void poolCreationFailureFailsEveryHandleAndPanicsOnce() {
        service.stop();
        clock.tick();
        service = newService(new DataSourceFactory() {
            @Override
            public CloseableDataSource create() {
                throw new IllegalStateException("database unreachable");
            }

            @Override
            public CloseableDataSource create(String poolName) {
                return create();
            }
        });
        service.start();

        PersistenceDomainHandle firstHandle = service.ensureDomainReady(sampleConfig("first_domain", 1));
        PersistenceDomainHandle secondHandle = service.ensureDomainReady(sampleConfig("second_domain", 1));
        PersistenceDomainHandle handleWithoutSchema = service.createHandleWithoutSchemaStep(new PersistenceDomain("reader_domain"));
        clock.tick();

        assertRefuses(firstHandle, IllegalStateException.class);
        assertRefuses(secondHandle, IllegalStateException.class);
        assertThatThrownBy(handleWithoutSchema::getConnection).isInstanceOf(PersistenceDomainUnavailableException.class);
        assertThat(panicCauses()).singleElement().satisfies(cause -> assertThat(cause).hasMessage("database unreachable"));
    }

    @Test
    void handleFromStoppedServiceStaysPendingAndRefuses() {
        service.stop();

        PersistenceDomainHandle handle = service.ensureDomainReady(sampleConfig("stopped_domain", 1));
        clock.tick();

        assertThatThrownBy(handle::getConnection).isInstanceOf(PersistenceDomainUnavailableException.class).hasNoCause();
        assertThat(panicCauses()).isEmpty();
        service = null;
    }

    @Test
    void handleWithoutSchemaStepRefusesBeforeThePoolExistsAndCreatesNoTable() {
        var domain = new PersistenceDomain("reader_domain");
        PersistenceDomainHandle handle = service.createHandleWithoutSchemaStep(domain);
        assertThatThrownBy(handle::getConnection).isInstanceOf(PersistenceDomainUnavailableException.class);

        clock.tick();

        assertConnects(handle);
        assertThat(postgres.schemaVersionStored(domain.name())).isFalse();
    }

    private PersistenceDomainServiceImpl newService(DataSourceFactory delegate) {
        DataSourceFactory recordingFactory = new DataSourceFactory() {
            @Override
            public CloseableDataSource create() {
                return create("unnamed");
            }

            @Override
            public CloseableDataSource create(String poolName) {
                createdPoolNames.add(poolName);
                CloseableDataSource pool = delegate.create(poolName);
                return new CloseableDataSource() {
                    @Override
                    public Connection getConnection() throws SQLException {
                        return pool.getConnection();
                    }

                    @Override
                    public void close() {
                        closedPoolCount++;
                        pool.close();
                    }
                };
            }
        };
        return new PersistenceDomainServiceImpl(recordingFactory,
                                                () -> executor,
                                                failureRegistry,
                                                lifecycleControl,
                                                POOL_NAME);
    }

    /// Makes every rollback on the connections of its pool throw without rolling back. The message of the failure quotes [#ROW_VALUE], as the message of
    /// a database error can.
    private static DataSourceFactory rollbackFailingDataSourceFactory() {
        DataSourceFactory delegate = postgres.dataSourceFactory();
        return () -> {
            CloseableDataSource pool = delegate.create();
            return new CloseableDataSource() {
                @Override
                public Connection getConnection() throws SQLException {
                    Connection connection = pool.getConnection();
                    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (_, method, args) -> {
                        if ("rollback".equals(method.getName())) {
                            throw new SQLException("Simulated failure. Detail: Failing row contains (" + ROW_VALUE + ").", ROLLBACK_FAILURE_SQL_STATE);
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
                }

                @Override
                public void close() {
                    pool.close();
                }
            };
        };
    }

    private void recordReadyStep(Connection connection, boolean freshlyInitialised) throws SQLException {
        assertThat(connection.getAutoCommit()).as("the step runs inside the domain's transaction").isFalse();
        readyStepRuns.add(freshlyInitialised);
    }

    private static PersistenceDomainConfig sampleConfig(String domainName, int schemaVersion) {
        return new PersistenceDomainConfig(new PersistenceDomain(domainName),
                                           schemaVersion,
                                           List.of(CREATE_SAMPLE_TABLE_SQL),
                                           PersistenceDomainMigrator.FAIL_ON_MIGRATION);
    }

    private void assertConnects(PersistenceDomainHandle handle) {
        CompletableFuture<Boolean> connectionCheck = executor.submit(() -> connects(handle));
        clock.tick();
        assertThat(connectionCheck).succeedsWithin(Duration.ZERO).isEqualTo(true);
    }

    private static boolean connects(PersistenceDomainHandle handle) {
        return getAsUnchecked(() -> {
            try (Connection connection = handle.getConnection()) {
                return connection.isValid(1);
            }
        });
    }

    private void assertRefuses(PersistenceDomainHandle handle, Class<? extends Throwable> rootCauseType) {
        CompletableFuture<Connection> attempt = executor.submit(handle::getConnection);
        clock.tick();
        assertThat(attempt).failsWithin(Duration.ZERO)
                           .withThrowableOfType(Exception.class)
                           .havingCause()
                           .isInstanceOf(PersistenceDomainUnavailableException.class)
                           .withRootCauseInstanceOf(rootCauseType);
    }

    private void assertDomainState(PersistenceDomain domain) {
        assertThat(readSchemaVersion(domain.name())).isEqualTo(1);
        assertThat(postgres.tableExists(domain.prefix() + "sample")).isTrue();
    }

    private int readSchemaVersion(String domainName) {
        return getAsUnchecked(() -> {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(PersistenceDomainServiceImpl.SELECT_VERSION_SQL)) {
                statement.setString(1, domainName);
                try (ResultSet rs = statement.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    return rs.getInt(1);
                }
            }
        });
    }

    private boolean columnExists(String tableName, String columnName) {
        return getAsUnchecked(() -> {
            try (Connection connection = dataSource.getConnection();
                 PreparedStatement statement = connection.prepareStatement(SELECT_COLUMN_EXISTS_SQL)) {
                statement.setString(1, tableName);
                statement.setString(2, columnName);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next();
                }
            }
        });
    }

    private List<Throwable> panicCauses() {
        return lifecycleControl.panics().stream().map(Panic::cause).toList();
    }
}
