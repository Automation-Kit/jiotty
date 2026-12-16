package net.yudichev.jiotty.persistence.recording;

import jakarta.inject.Provider;
import net.yudichev.jiotty.adminalerts.TestAdminAlertService;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.SingleThreadedSchedulingExecutor;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.MoreThrowables;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.persistence.db.CloseableDataSource;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.domain.PersistenceDomain;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainMigrator;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainServiceImpl;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainUnavailableException;
import net.yudichev.jiotty.persistence.recording.PostgresqlDestination.Column;
import net.yudichev.jiotty.persistence.test.EmbeddedPostgresExtension;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.persistence.recording.PostgresqlDestinationImpl.INSERT_FAILURE_TITLE_PREFIX;
import static net.yudichev.jiotty.persistence.recording.PostgresqlDestinationImpl.QUERY_FAILURE_TITLE_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PostgresqlDestinationImplTest {
    private static final String CREATE_AUX_TABLE_SQL = "CREATE TABLE IF NOT EXISTS %TABLE_NAME%_init (id integer);";
    private static final String ADD_AUX_NOTE_COLUMN_SQL = "ALTER TABLE %TABLE_NAME%_init ADD COLUMN note text;";
    private static final String QUERY_TEMPLATE =
            "SELECT %TIMESTAMP%, label, amount FROM %TABLE_NAME% WHERE %USER_CONDITION% ORDER BY %TIMESTAMP%";
    private static final String SELECT_COLUMN_EXISTS_SQL =
            "SELECT column_name FROM information_schema.columns WHERE table_schema='public' AND table_name=? AND column_name=?";
    private static final String SELECT_INDEX_EXISTS_SQL =
            "SELECT indexname FROM pg_indexes WHERE schemaname='public' AND indexname=?";
    private static final String SAMPLE_TABLE_NAME = PostgresqlDestination.PsqlConfig.tableName(new PersistenceDomain("sample"));
    private static final String SAMPLE_AUX_TABLE_NAME = SAMPLE_TABLE_NAME + "_init";
    /// A value that the message of a database error quotes, as a row's value or a query parameter.
    private static final String ROW_VALUE = "u-row-7f3a";
    @RegisterExtension
    private static final EmbeddedPostgresExtension postgres = new EmbeddedPostgresExtension();
    private final TestAdminAlertService alertService = new TestAdminAlertService();
    private LogCapture logCapture;
    @Mock
    private ApplicationLifecycleControl lifecycleControl;
    private DataSource dataSource;
    /// Shared by the [PostgresqlDestinationImpl] and the [PersistenceDomainServiceImpl] under test, as [RecordingModule] wires them.
    private SingleThreadedSchedulingExecutor executor;
    private PersistenceDomainServiceImpl domainService;
    private PostgresqlDestinationImpl destination;
    private DataSourceFactory dataSourceFactory;

    @BeforeEach
    void setUp() {
        logCapture = LogCapture.capture(PostgresqlDestinationImpl.class, Level.DEBUG);
        dataSource = postgres.dataSource();
        dataSourceFactory = postgres.dataSourceFactory();
        executor = new SingleThreadedSchedulingExecutor("recording-test");
        startDestination(dataSourceFactory);
    }

    @AfterEach
    void tearDown() {
        Closeable.closeIfNotNull(destination, domainService == null ? null : domainService::stop, executor, logCapture);
    }

    static Stream<Optional<String>> recordsAndReadsRows() {
        return Stream.of(Optional.empty(), Optional.of("userId"));
    }

    @ParameterizedTest
    @MethodSource
    void recordsAndReadsRows(Optional<String> userId) throws Exception {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(CREATE_AUX_TABLE_SQL),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        var recorder = destination.createRecorder(config, userId);
        var reader = destination.createReader(config, userId);

        flushExecutor();

        assertThat(postgres.tableExists(SAMPLE_TABLE_NAME)).isTrue();
        assertThat(postgres.tableExists(SAMPLE_AUX_TABLE_NAME)).isTrue();

        var start = Instant.parse("2024-01-01T00:00:00Z");
        recorder.record(start, new SampleRecord("first", 1));
        recorder.record(start, new SampleRecord("first", 1));
        recorder.record(start.plusSeconds(5), new SampleRecord("second", 2));
        flushExecutor();

        var rows = new ArrayList<SampleRow>();
        reader.query(QUERY_TEMPLATE,
                     _ -> {
                     },
                     row -> {
                         var timestamp = row.timestampReader().get();
                         var label = row.rs().getString(2);
                         var amount = row.rs().getInt(3);
                         rows.add(new SampleRow(timestamp, label, amount));
                     })
              .get(5, SECONDS);

        assertThat(rows).hasSize(2);
        assertThat(rows.getFirst().label()).isEqualTo("first");
        assertThat(rows.getFirst().amount()).isEqualTo(1);
        assertThat(rows.get(1).label()).isEqualTo("second");
        assertThat(rows.get(1).amount()).isEqualTo(2);
    }

    @Test
    void queryRunsOnTheSuppliedExecutor() throws Exception {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        var recorder = destination.createRecorder(config, Optional.of("userId"));
        var reader = destination.createReader(config, Optional.of("userId"));
        flushExecutor();
        recorder.record(Instant.parse("2024-01-01T00:00:00Z"), new SampleRecord("only", 1));
        flushExecutor();

        // A synchronous marking executor: proves the query overload runs the row handling on the supplied executor, not the reader's own recording executor.
        var ranOnSuppliedExecutor = new boolean[1];
        Executor suppliedExecutor = command -> {
            ranOnSuppliedExecutor[0] = true;
            command.run();
        };
        var rows = new ArrayList<SampleRow>();
        reader.query(suppliedExecutor,
                     QUERY_TEMPLATE,
                     _ -> {
                     },
                     row -> rows.add(new SampleRow(row.timestampReader().get(), row.rs().getString(2), row.rs().getInt(3))))
              .get(5, SECONDS);

        assertThat(ranOnSuppliedExecutor[0]).as("query ran on the supplied executor").isTrue();
        assertThat(rows).singleElement().satisfies(only -> {
            assertThat(only.label()).isEqualTo("only");
            assertThat(only.amount()).isEqualTo(1);
        });
    }

    @Test
    void deleterRemovesRowsForGivenUserOnly() throws Exception {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        var recorder = destination.createRecorder(config, Optional.of("userId"));
        flushExecutor();

        var start = Instant.parse("2024-01-01T00:00:00Z");
        recorder.record(start, new SampleRecord("a", 1));
        recorder.record(start.plusSeconds(5), new SampleRecord("b", 2));
        flushExecutor();

        // another user's row in the same table must be preserved
        insertRow(dataSource, "other", "keep", 9);

        // the deleter targets the given user ("userId"), leaving "other" untouched
        var deleter = destination.createDeleter(config, Optional.of("userId"));
        int deleted = deleter.delete("DELETE FROM %TABLE_NAME% WHERE %USER_CONDITION%").get(5, SECONDS);

        assertThat(deleted).isEqualTo(2);
        assertThat(rowCount(dataSource, "userId")).isZero();
        assertThat(rowCount(dataSource, "other")).isEqualTo(1);
    }

    @Test
    void deleterTreatsMissingTableAsNoRows() throws Exception {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "neverrecorded",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        var deleter = destination.createDeleter(config, Optional.of("userId"));

        int deleted = deleter.delete("DELETE FROM %TABLE_NAME% WHERE %USER_CONDITION%").get(5, SECONDS);

        assertThat(deleted).isZero();
    }

    /// A delete whose statement the database rejects fails its future. The message of the database error quotes a value of the statement, and the
    /// future's failure carries the SQLState and not that value.
    @Test
    void deleteRejectedByTheDatabase_failsCarryingTheSqlStateAlone() {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "deleterejected",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        // The recorder creates the table.
        destination.createRecorder(config, Optional.of("userId"));
        flushExecutor();
        var deleter = destination.createDeleter(config, Optional.of("userId"));

        CompletableFuture<Integer> delete = deleter.delete("DELETE FROM %TABLE_NAME% WHERE %USER_CONDITION% AND amount = CAST('" + ROW_VALUE + "' AS integer)");

        assertThat(delete).failsWithin(Duration.ofSeconds(5))
                          .withThrowableOfType(Exception.class)
                          .satisfies(failure -> assertThat(humanReadableMessage(failure)).contains("SQLState 22P02")
                                                                                         .doesNotContain(ROW_VALUE));
    }

    @Test
    void runsPostInitStatementsOnFreshInstallOnly() throws Exception {
        var postInit = "CREATE INDEX " + SAMPLE_TABLE_NAME + "_label_idx ON %TABLE_NAME% (label);";
        var configV1 = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                              "sample",
                                                              1,
                                                              List.of(),
                                                              List.of(postInit),
                                                              PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                              sampleColumns());
        destination.createRecorder(configV1, Optional.of("userId"));
        flushExecutor();

        assertThat(indexExists(dataSource, SAMPLE_TABLE_NAME + "_label_idx")).isTrue();

        // Recreating the recorder against an already-initialised domain must NOT re-run post-init (which would fail on duplicate index).
        destination.createRecorder(configV1, Optional.of("userId"));
        flushExecutor();

        assertThat(indexExists(dataSource, SAMPLE_TABLE_NAME + "_label_idx")).isTrue();
    }

    @Test
    void appliesMigrationStatements() throws Exception {
        var configV1 = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                              "sample",
                                                              1,
                                                              List.of(CREATE_AUX_TABLE_SQL),
                                                              PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                              sampleColumns());
        destination.createRecorder(configV1, Optional.of("userId"));
        flushExecutor();

        assertThat(columnExists(dataSource, SAMPLE_AUX_TABLE_NAME, "note")).isFalse();

        PersistenceDomainMigrator migrator = toVersion -> toVersion == 2 ? List.of(ADD_AUX_NOTE_COLUMN_SQL) : List.of();
        var configV2 = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                              "sample",
                                                              2,
                                                              List.of(CREATE_AUX_TABLE_SQL),
                                                              migrator,
                                                              sampleColumns());
        destination.createRecorder(configV2, Optional.of("userId"));
        flushExecutor();

        assertThat(columnExists(dataSource, SAMPLE_AUX_TABLE_NAME, "note")).isTrue();
    }

    @Test
    void recorderInitialisationDuringDomainServiceShutdownIsSkippedQuietly() {
        domainService.stop();

        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(CREATE_AUX_TABLE_SQL),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        destination.createRecorder(config, Optional.of("userId"));
        flushExecutor();

        // The domain service declined initialisation because it is stopped, so the recorder table was never created and no error escaped.
        assertThat(postgres.tableExists(SAMPLE_TABLE_NAME)).isFalse();
    }

    /// When a recorder's domain fails to initialise, the application panics and the recorder raises no alert of its own. It stores neither a record queued
    /// before the failure nor one queued after it.
    @Test
    void recorderWhoseDomainFailsPanicsAndRecordsNothing() {
        // A domain that no other test has initialised, so the service runs its init statements, including the failing "THIS IS NOT SQL;".
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "initfailure",
                                                            1,
                                                            List.of("THIS IS NOT SQL;"),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());

        Recorder<SampleRecord> recorder = destination.createRecorder(config, Optional.empty());
        recorder.record(Instant.EPOCH, new SampleRecord("before", 1));
        flushExecutor();
        recorder.record(Instant.EPOCH.plusSeconds(1), new SampleRecord("after", 2));
        flushExecutor();

        verify(lifecycleControl).panic(anyString(), isA(RuntimeException.class));
        assertThat(alertService.activeAlertsById()).isEmpty();
        assertThat(postgres.tableExists(config.tableName())).isFalse();
    }

    /// The recorder table is created in the domain's schema step, so a column type that the server rejects fails the domain: the application panics and
    /// no `domain_meta` row is left behind.
    @Test
    void recorderWhoseTableCannotBeCreatedPanicsAndLeavesNoDomain() {
        String domainName = "tablefailure";
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            domainName,
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            List.of(new Column<SampleRecord, String>("label",
                                                                                                     "no_such_type",
                                                                                                     false,
                                                                                                     "?",
                                                                                                     input -> input.stmt()
                                                                                                                   .setString(input.colIdx(),
                                                                                                                              input.record().label()))));

        destination.createRecorder(config, Optional.empty());
        flushExecutor();

        verify(lifecycleControl).panic(anyString(), isA(RuntimeException.class));
        assertThat(postgres.tableExists(config.tableName())).isFalse();
        assertThat(postgres.schemaVersionStored(domainName)).isFalse();
    }

    /// A recorder is usable at once: a record made straight after the recorder is created is stored, behind the domain's schema step.
    @Test
    void recordStraightAfterCreatingTheRecorderIsStored() throws Exception {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());

        destination.createRecorder(config, Optional.of("userId")).record(Instant.EPOCH, new SampleRecord("first", 1));
        flushExecutor();

        assertThat(rowCount(dataSource, "userId")).isOne();
        assertThat(alertService.activeAlertsById()).isEmpty();
    }

    /// A reader query whose pool could not be created fails its future and raises no alert of its own: the service has already panicked the application
    /// over the failure to create the pool.
    @Test
    void readerQueryFailsWithoutAnAlertWhenThePoolCouldNotBeCreated() {
        Closeable.closeIfNotNull(destination, domainService::stop);
        startDestination(() -> {
            throw new IllegalStateException("database unreachable");
        });
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());

        CompletableFuture<Void> query = destination.createReader(config, Optional.of("userId")).query(QUERY_TEMPLATE, _ -> {}, _ -> {});

        assertThat(query).failsWithin(Duration.ofSeconds(5)).withThrowableThat().havingRootCause().isInstanceOf(PersistenceDomainUnavailableException.class);
        verify(lifecycleControl).panic(anyString(), isA(IllegalStateException.class));
        assertThat(alertService.activeAlertsById()).isEmpty();
    }

    /// A run of failing inserts is one alert bundle carrying an event per failure — a SQLState that changes mid-outage still reaches an operator — and the
    /// first insert that succeeds resolves it.
    @Test
    void insertFailuresRaiseOneAlertPerFailureAndTheNextSuccessResolvesIt() {
        var connections = new FailableDataSourceFactory(dataSourceFactory);
        Closeable.closeIfNotNull(destination, domainService::stop);
        startDestination(connections);

        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "insertfailure",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        Recorder<SampleRecord> recorder = destination.createRecorder(config, Optional.empty());
        flushExecutor();

        connections.failing = true;
        recorder.record(Instant.EPOCH, new SampleRecord("first", 1));
        recorder.record(Instant.EPOCH.plusSeconds(1), new SampleRecord("second", 2));
        flushExecutor();

        // Each event's description is `SQLState ` followed by the SQLState, and no log line contains the value that the database error's message quotes
        // (see workspace/GDPR.md §4.3). An operator acts on the SQLState.
        assertThat(alertService.activeAlertsById().values()).singleElement()
                                                            .satisfies(alert -> assertThat(alertService.eventsByAlertId(alert.id()))
                                                                    .as("one event per failure, so a changing SQLState reaches an operator")
                                                                    .hasSize(2)
                                                                    .allSatisfy(event -> assertThat(event.description()).isEqualTo("SQLState 08006")));
        assertThat(logCapture.lines()).flatMap(line -> line.text().toList()).isNotEmpty().noneMatch(text -> text.contains(ROW_VALUE));

        connections.failing = false;
        recorder.record(Instant.EPOCH.plusSeconds(2), new SampleRecord("third", 3));
        flushExecutor();

        assertThat(alertService.activeAlertsById()).as("the successful insert proves the condition cleared").isEmpty();
    }

    /// An insert that the database rejects raises the insert-failure alert. The detail of the Postgres error quotes the rejected row, and the row holds the
    /// user's data. The alert and its log line carry the SQLState and the error's stack trace, and neither carries the error's message.
    @Test
    void insertRejectedByTheDatabase_raisesAnAlertCarryingTheSqlStateAlone() {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "insertrejected",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            List.of(new Column<SampleRecord, String>("label",
                                                                                                     "text",
                                                                                                     false,
                                                                                                     "?",
                                                                                                     input -> input.stmt()
                                                                                                                   .setString(input.colIdx(),
                                                                                                                              input.record().label())),
                                                                    new Column<SampleRecord, Integer>("amount",
                                                                                                      "integer",
                                                                                                      false,
                                                                                                      "?",
                                                                                                      input -> input.stmt()
                                                                                                                    .setNull(input.colIdx(),
                                                                                                                             Types.INTEGER))));
        Recorder<SampleRecord> recorder = destination.createRecorder(config, Optional.empty());

        recorder.record(Instant.EPOCH, new SampleRecord(ROW_VALUE, 1));
        flushExecutor();

        assertThat(alertService.activeAlertsById().values()).singleElement().satisfies(alert -> {
            assertThat(alert.title()).isEqualTo(INSERT_FAILURE_TITLE_PREFIX + config.typeId());
            assertThat(alertService.eventsByAlertId(alert.id())).singleElement()
                                                                .satisfies(event -> assertThat(event.description()).isEqualTo("SQLState 23502"));
        });
        assertThat(logCapture.lines()).flatMap(line -> line.text().toList()).isNotEmpty().noneMatch(text -> text.contains(ROW_VALUE));
    }

    /// A query whose connection fails raises the query-failure alert and fails its future. The description of the alert's event is `SQLState` followed by
    /// the error's SQLState. Neither the future's failure nor any log line contains the row value that the message of the database error quotes.
    @Test
    void queryWhoseConnectionFails_failsAndRaisesAnAlert_bothCarryingTheSqlStateAlone() {
        var connections = new FailableDataSourceFactory(dataSourceFactory);
        Closeable.closeIfNotNull(destination, domainService::stop);
        startDestination(connections);
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "sample",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        Reader reader = destination.createReader(config, Optional.of("userId"));

        connections.failing = true;
        CompletableFuture<Void> query = reader.query(QUERY_TEMPLATE, _ -> {}, _ -> {});

        assertThat(query).failsWithin(Duration.ofSeconds(5))
                         .withThrowableOfType(Exception.class)
                         .satisfies(failure -> assertThat(humanReadableMessage(failure)).contains(QUERY_FAILURE_TITLE_PREFIX + config.typeId())
                                                                                        .contains("SQLState 08006")
                                                                                        .doesNotContain(ROW_VALUE));
        assertThat(alertService.activeAlertsById().values()).singleElement().satisfies(alert -> {
            assertThat(alert.title()).isEqualTo(QUERY_FAILURE_TITLE_PREFIX + config.typeId());
            assertThat(alertService.eventsByAlertId(alert.id())).singleElement()
                                                                .satisfies(event -> assertThat(event.description()).isEqualTo("SQLState 08006"));
        });
        assertThat(logCapture.lines()).flatMap(line -> line.text().toList()).isNotEmpty().noneMatch(text -> text.contains(ROW_VALUE));
    }

    /// A query whose statement the database rejects raises the query-failure alert and fails its future, as a failed connection does. The database
    /// error's message quotes the parameter value, and neither the future's failure nor any log line contains the parameter value.
    @Test
    void queryRejectedByTheDatabase_failsAndRaisesAnAlert_bothCarryingTheSqlStateAlone() {
        var config = new PostgresqlDestination.PsqlConfig<>(SampleRecord.class,
                                                            "queryrejected",
                                                            1,
                                                            List.of(),
                                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                            sampleColumns());
        // The recorder creates the table.
        destination.createRecorder(config, Optional.of("userId"));
        Reader reader = destination.createReader(config, Optional.of("userId"));
        flushExecutor();

        CompletableFuture<Void> query = reader.query("SELECT %TIMESTAMP%, label, amount FROM %TABLE_NAME% WHERE amount = CAST(? AS integer)",
                                                     input -> input.stmt().setString(1, ROW_VALUE),
                                                     _ -> {});

        assertThat(query).failsWithin(Duration.ofSeconds(5))
                         .withThrowableOfType(Exception.class)
                         .satisfies(failure -> assertThat(humanReadableMessage(failure)).contains(QUERY_FAILURE_TITLE_PREFIX + config.typeId())
                                                                                        .contains("SQLState 22P02")
                                                                                        .doesNotContain(ROW_VALUE));
        assertThat(alertService.activeAlertsById().values()).singleElement().satisfies(alert -> {
            assertThat(alert.title()).isEqualTo(QUERY_FAILURE_TITLE_PREFIX + config.typeId());
            assertThat(alertService.eventsByAlertId(alert.id())).singleElement()
                                                                .satisfies(event -> assertThat(event.description()).isEqualTo("SQLState 22P02"));
        });
        assertThat(logCapture.lines()).flatMap(line -> line.text().toList()).isNotEmpty().noneMatch(text -> text.contains(ROW_VALUE));
    }

    private void startDestination(DataSourceFactory poolFactory) {
        Provider<SchedulingExecutor> executorProvider = () -> executor;
        domainService = new PersistenceDomainServiceImpl(poolFactory,
                                                         executorProvider,
                                                         new ListenerBackedTaskExceptionHandlerRegistry(),
                                                         lifecycleControl,
                                                         "recording-test");
        domainService.start();
        destination = new PostgresqlDestinationImpl(executorProvider, domainService, alertService);
        destination.initialise();
        flushExecutor();
    }

    private static boolean indexExists(DataSource dataSource, String indexName) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_INDEX_EXISTS_SQL)) {
            statement.setString(1, indexName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean columnExists(DataSource dataSource, String tableName, String columnName) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(SELECT_COLUMN_EXISTS_SQL)) {
            statement.setString(1, tableName);
            statement.setString(2, columnName);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void insertRow(DataSource dataSource, String userId, String label, int amount) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO " + SAMPLE_TABLE_NAME + " (user_id, timestamp, label, amount) VALUES (?, now(), ?, ?)")) {
            statement.setString(1, userId);
            statement.setString(2, label);
            statement.setInt(3, amount);
            statement.executeUpdate();
        }
    }

    private static int rowCount(DataSource dataSource, String userId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT count(*) FROM " + SAMPLE_TABLE_NAME + " WHERE user_id = ?")) {
            statement.setString(1, userId);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private static List<Column<SampleRecord, ?>> sampleColumns() {
        return List.of(new Column<>("label",
                                    "text",
                                    false,
                                    "?",
                                    input -> input.stmt().setString(input.colIdx(), input.record().label())),
                       new Column<>("amount",
                                    "integer",
                                    false,
                                    "?",
                                    input -> input.stmt().setInt(input.colIdx(), input.record().amount())));
    }

    private void flushExecutor() {
        MoreThrowables.asUnchecked(() -> executor.submit(() -> null).get(5, SECONDS));
    }

    /// Switches between the real pool and one whose connections fail, so a test can let start-up succeed and then break the inserts.
    private static final class FailableDataSourceFactory implements DataSourceFactory {
        private final DataSourceFactory delegate;
        private boolean failing;

        private FailableDataSourceFactory(DataSourceFactory delegate) {
            this.delegate = checkNotNull(delegate);
        }

        @Override
        public CloseableDataSource create() {
            CloseableDataSource delegateDataSource = delegate.create();
            return new CloseableDataSource() {
                @Override
                public Connection getConnection() throws SQLException {
                    if (failing) {
                        throw new SQLException("connection lost. Detail: Failing row contains (" + ROW_VALUE + ", 1).", "08006");
                    }
                    return delegateDataSource.getConnection();
                }

                @Override
                public void close() {
                    delegateDataSource.close();
                }
            };
        }
    }

    private record SampleRecord(String label, int amount) {
        private SampleRecord {
            checkNotNull(label, "label");
        }
    }

    private record SampleRow(Instant timestamp, String label, int amount) {
        private SampleRow {
            checkNotNull(timestamp, "timestamp");
            checkNotNull(label, "label");
        }
    }
}
