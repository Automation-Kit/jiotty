package net.yudichev.jiotty.persistence.domain;

import com.google.common.annotations.VisibleForTesting;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.inject.BindingSpec;
import net.yudichev.jiotty.persistence.db.CloseableDataSource;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.db.SqlFailures;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;
import static net.yudichev.jiotty.persistence.domain.PersistenceDomainConfig.DOMAIN_PREFIX_PLACEHOLDER;
import static net.yudichev.jiotty.persistence.domain.PersistenceDomainModule.Dependency;
import static net.yudichev.jiotty.persistence.domain.PersistenceDomainModule.PoolName;

/// A [PersistenceDomainService] that owns one connection pool and panics the application through [ApplicationLifecycleControl#panic(String, Throwable)]
/// when creating the pool or a domain's schema step fails. Its executor, on which it runs every schema step, is the one that
/// [PersistenceDomainModule.Builder#setExecutor(BindingSpec)] sets.
///
/// When a schema step fails with an [SQLException] in its causal chain, the cause passed to [ApplicationLifecycleControl#panic(String, Throwable)] is the
/// result of [SqlFailures#withoutDatabaseMessage] for the first [SQLException] in the chain. Each later connection request on a [PersistenceDomainHandle]
/// of the domain fails with that cause.
// LoggingSimilarMessage — every SQL-execution helper logs the resolved statement with the same "Executing" debug line by convention
@SuppressWarnings({"JDBCPrepareStatementWithNonConstantString", "LoggingSimilarMessage"})
public final class PersistenceDomainServiceImpl extends BaseLifecycleComponent implements PersistenceDomainService {
    @VisibleForTesting
    public static final String META_TABLE = "domain_meta";
    @VisibleForTesting
    public static final String UPDATE_VERSION_SQL = "UPDATE " + META_TABLE + " SET schema_version=? WHERE domain_name=?";
    @VisibleForTesting
    public static final String SELECT_VERSION_SQL = "SELECT schema_version FROM " + META_TABLE + " WHERE domain_name=?";
    private static final Logger logger = LogManager.getLogger(PersistenceDomainServiceImpl.class);
    private static final String CREATE_META_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS " + META_TABLE + " (domain_name text primary key, schema_version integer);";
    private static final String LOCK_SQL = "SELECT pg_advisory_xact_lock(hashtext(?));";
    private static final String INSERT_VERSION_SQL = "INSERT INTO " + META_TABLE + " (domain_name, schema_version) VALUES (?,?)";

    private final DataSourceFactory dataSourceFactory;
    private final Provider<SchedulingExecutor> executorProvider;
    private final TaskFailureReporter taskFailureReporter;
    private final ApplicationLifecycleControl applicationLifecycleControl;
    private final String poolName;
    /// The outcome of each domain whose schema step this start has run, by domain name.
    private final Map<String, DomainOutcome> outcomesByDomainName = new HashMap<>();

    /// Set once, by [#createPool()] on this service's executor; `null` until then, and stays `null` if creating the pool failed. Volatile because a handle
    /// from [#createHandleWithoutSchemaStep(PersistenceDomain)] may be asked for a connection on any thread; a [GatedHandle] reads its own non-volatile copy.
    private volatile @Nullable CloseableDataSource pool;
    /// Why creating the pool failed, `null` before [#createPool()] has run and after it succeeded.
    private @Nullable Throwable poolFailure;
    private SchedulingExecutor executor;

    @Inject
    public PersistenceDomainServiceImpl(@Dependency DataSourceFactory dataSourceFactory,
                                        @Dependency Provider<SchedulingExecutor> executorProvider,
                                        TaskFailureReporter taskFailureReporter,
                                        ApplicationLifecycleControl applicationLifecycleControl,
                                        @PoolName String poolName) {
        this.dataSourceFactory = checkNotNull(dataSourceFactory);
        this.executorProvider = checkNotNull(executorProvider);
        this.taskFailureReporter = checkNotNull(taskFailureReporter);
        this.applicationLifecycleControl = checkNotNull(applicationLifecycleControl);
        this.poolName = checkNotNull(poolName);
    }

    /// Queues the pool's creation as this service's first task on the executor, so that every schema step runs after the pool's creation.
    @Override
    protected void doStart() {
        executor = executorProvider.get();
        executor.execute("createPool", () -> ifNotStopped(this::createPool));
    }

    /// Closes the pool on the executor, after every task already queued on it, so that a write which a handle's user queued before the stop gets its
    /// connection.
    @Override
    protected void doStop() {
        executor.executeClose(name(), logger, () -> pool);
    }

    @Override
    public PersistenceDomainHandle ensureDomainReady(PersistenceDomainConfig config, ReadyStep readyStep) {
        checkNotNull(config);
        checkNotNull(readyStep);
        var handle = new GatedHandle(config.domain());
        // The schema step is queued while this service is started; at any other time, the handle throws PersistenceDomainUnavailableException on every call.
        whenNotLifecycling(() -> {
            if (isStartedPlain()) {
                executor.execute("ensureDomainReady", () -> ifNotStopped(() -> makeReady(handle, config, readyStep)));
            }
        });
        return handle;
    }

    @Override
    public PersistenceDomainHandle createHandleWithoutSchemaStep(PersistenceDomain domain) {
        checkNotNull(domain);
        return () -> {
            CloseableDataSource currentPool = pool;
            if (currentPool == null) {
                throw new PersistenceDomainUnavailableException("The connection pool of domain " + domain.name() + " is not available");
            }
            return currentPool.getConnection();
        };
    }

    private void createPool() {
        try {
            pool = dataSourceFactory.create(poolName);
        } catch (RuntimeException e) {
            poolFailure = e;
            applicationLifecycleControl.panic("Connection pool " + poolName + " could not be created", e);
        }
    }

    private void makeReady(GatedHandle handle, PersistenceDomainConfig config, ReadyStep readyStep) {
        if (poolFailure != null) {
            handle.fail(poolFailure);
            return;
        }
        CloseableDataSource readyPool = pool;
        assert readyPool != null : "the pool is created before every schema step, and its failure is handled above";
        String domainName = config.domain().name();
        DomainOutcome outcome = outcomesByDomainName.get(domainName);
        if (outcome == null || outcome.schemaVersion() != config.schemaVersion()) {
            outcome = runSchemaStep(readyPool, config, readyStep);
            outcomesByDomainName.put(domainName, outcome);
        }
        if (outcome.failure() == null) {
            handle.ready(readyPool);
        } else {
            handle.fail(outcome.failure());
        }
    }

    /// Panics the application on a failure, which discards every task already queued on the executor before any of them can reach the handle.
    private DomainOutcome runSchemaStep(CloseableDataSource readyPool, PersistenceDomainConfig config, ReadyStep readyStep) {
        try {
            ensureDomainReadySync(readyPool, config, readyStep);
            return new DomainOutcome(config.schemaVersion(), null);
        } catch (RuntimeException e) {
            RuntimeException failure = withoutDatabaseMessage(e);
            applicationLifecycleControl.panic("Persistence domain " + config.domain().name() + " failed to initialise", failure);
            return new DomainOutcome(config.schemaVersion(), failure);
        }
    }

    private void ensureDomainReadySync(CloseableDataSource readyPool, PersistenceDomainConfig config, ReadyStep readyStep) {
        String domainName = config.domain().name();
        try (Connection connection = readyPool.getConnection()) {
            connection.setAutoCommit(false);
            try {
                execute(connection, CREATE_META_TABLE_SQL);
                acquireAdvisoryLock(connection, domainName);
                Integer storageVersion = selectCurrentVersion(connection, domainName);
                int targetVersion = config.schemaVersion();
                logger.info("[{}] Schema version in storage {}, target {}", domainName, storageVersion, targetVersion);
                boolean freshlyInitialised = false;
                if (storageVersion == null) {
                    logger.info("[{}] Initialising persistence domain", domainName);
                    executeAll(connection, config, config.initStatements());
                    insertVersion(connection, domainName, targetVersion);
                    freshlyInitialised = true;
                } else if (storageVersion < targetVersion) {
                    migrate(connection, config, storageVersion, targetVersion);
                } else if (storageVersion > targetVersion) {
                    throw new UnsupportedOperationException("Domain " + domainName + " has newer schema version " + storageVersion
                                                            + " than target " + targetVersion);
                }
                readyStep.run(connection, freshlyInitialised);
                connection.commit();
            } catch (@SuppressWarnings("OverlyBroadCatchBlock") Exception e) {
                try {
                    connection.rollback();
                    connection.setAutoCommit(true);
                } catch (SQLException rollbackException) {
                    // The connection goes back to the pool mid-transaction, so this is escalated; the failure that caused the rollback is rethrown below and
                    // reported in its own right. Auto-commit stays off, because restoring auto-commit would commit the statements that the rollback failed
                    // to discard.
                    taskFailureReporter.onTaskException("rolling back schema migration of domain " + domainName,
                                                        SqlFailures.withoutDatabaseMessage(rollbackException));
                }
                throw e;
            }
            try {
                connection.setAutoCommit(true);
            } catch (SQLException ignored) {
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialise domain " + domainName, e);
        }
    }

    private static void migrate(Connection connection, PersistenceDomainConfig config, int storageVersion, int targetVersion) throws SQLException {
        String domainName = config.domain().name();
        for (int v = storageVersion + 1; v <= targetVersion; v++) {
            List<String> statements = config.migrator().getMigrationStatements(v);
            logger.info("[{}] Migrating schema from v{} to v{} ({} statements)", domainName, v - 1, v, statements.size());
            executeAll(connection, config, statements);
            updateVersion(connection, domainName, v);
        }
    }

    private static void executeAll(Connection connection, PersistenceDomainConfig config, List<String> statements) throws SQLException {
        for (String sql : statements) {
            String expanded = expandSql(config, sql);
            execute(connection, expanded);
        }
    }

    private static String expandSql(PersistenceDomainConfig config, String sql) {
        return sql.replace("%DOMAIN%", config.domain().name())
                  .replace(DOMAIN_PREFIX_PLACEHOLDER, config.domain().prefix());
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            logger.debug("Executing {}", sql);
            statement.execute(sql);
        }
    }

    private static void acquireAdvisoryLock(Connection connection, String domainName) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(LOCK_SQL)) {
            stmt.setString(1, domainName);
            logger.debug("Acquiring advisory lock for domain {}", domainName);
            stmt.execute();
        }
    }

    private static @Nullable Integer selectCurrentVersion(Connection connection, String domainName) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(SELECT_VERSION_SQL)) {
            stmt.setString(1, domainName);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    private static void insertVersion(Connection connection, String domainName, int version) throws SQLException {
        doUpdate(connection, INSERT_VERSION_SQL, 1, stmt -> {
            stmt.setString(1, domainName);
            stmt.setInt(2, version);
        });
    }

    private static void updateVersion(Connection connection, String domainName, int version) throws SQLException {
        doUpdate(connection, UPDATE_VERSION_SQL, 1, stmt -> {
            stmt.setInt(1, version);
            stmt.setString(2, domainName);
        });
    }

    private static void doUpdate(Connection connection, String sql, int expectedRowsUpdated, SqlConsumer<PreparedStatement> paramSetter) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(sql)) {
            paramSetter.accept(stmt);
            logger.debug("Executing update {}", sql);
            int rows = stmt.executeUpdate();
            checkState(rows == expectedRowsUpdated, "rows updated expected %s but was %s in %s", expectedRowsUpdated, rows, sql);
        }
    }

    /// @return one of:
    /// - `failure`, when its causal chain holds no [SQLException]
    /// - otherwise, the result of [SqlFailures#withoutDatabaseMessage] for the first [SQLException] in the chain
    private static RuntimeException withoutDatabaseMessage(RuntimeException failure) {
        return findInCausalChain(failure, SQLException.class).map(SqlFailures::withoutDatabaseMessage).orElse(failure);
    }

    @FunctionalInterface
    private interface SqlConsumer<T> {
        void accept(T target) throws SQLException;
    }

    /// @param schemaVersion the target version of the step; a call for another version runs the step again
    /// @param failure       why the step failed, `null` if it succeeded
    private record DomainOutcome(int schemaVersion, @Nullable Throwable failure) {
    }

    /// A [PersistenceDomainHandle] that refuses connections until its domain's schema step has succeeded, and refuses every connection once the step has
    /// failed.
    // FieldAccessNotGuarded — @GuardedBy marks executor confinement, which IntelliJ's lock analysis cannot see
    // InnerClassMayBeStatic — the guard names the enclosing service's executor
    @SuppressWarnings({"FieldAccessNotGuarded", "InnerClassMayBeStatic"})
    private final class GatedHandle implements PersistenceDomainHandle {
        private final PersistenceDomain domain;
        /// The pool once the domain is ready, `null` until then and after a failure.
        @GuardedBy("PersistenceDomainServiceImpl.this.executor")
        private @Nullable CloseableDataSource readyPool;
        /// Why the domain could not be made ready, `null` while it is pending and once it is ready.
        @GuardedBy("PersistenceDomainServiceImpl.this.executor")
        private @Nullable Throwable failure;

        public GatedHandle(PersistenceDomain domain) {
            this.domain = checkNotNull(domain);
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (readyPool == null) {
                throw failure == null
                      ? new PersistenceDomainUnavailableException("Persistence domain " + domain.name() + " is not ready")
                      : new PersistenceDomainUnavailableException("Persistence domain " + domain.name() + " failed to initialise", failure);
            }
            return readyPool.getConnection();
        }

        public void ready(CloseableDataSource pool) {
            readyPool = pool;
        }

        public void fail(Throwable cause) {
            failure = cause;
        }
    }
}
