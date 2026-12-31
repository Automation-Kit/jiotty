package net.yudichev.jiotty.persistence.test;

import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import net.yudichev.jiotty.persistence.db.CloseableDataSource;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainServiceImpl;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicReference;

import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.net.LoopbackPorts.findFreeLoopbackPort;

/// Boots a real Postgres for the test class that registers this extension, and drops the Postgres schema between tests.
///
/// An instance serves one test class at a time: while one class is using it, [#beforeAll] fails for any other class with a message that names both
/// classes. Each concrete test class must therefore register its own instance in a static field.
///
/// [#dataSource()] is **one pooled** [DataSource], which bounds the open sockets by the pool size. Zonky's [EmbeddedPostgres#getPostgresDatabase()]
/// opens a fresh TCP connection per [DataSource#getConnection()], and the stores under test take a connection per query. Unpooled, the stores exhaust the
/// machine's ephemeral port range within one class, and every later connect fails with `BindException: Can't assign requested address`.
public final class EmbeddedPostgresExtension implements BeforeAllCallback, AfterEachCallback, AfterAllCallback {
    private static final Logger logger = LogManager.getLogger(EmbeddedPostgresExtension.class);

    private static final String DROP_SCHEMA_SQL = "DROP SCHEMA IF EXISTS public CASCADE";
    private static final String CREATE_SCHEMA_SQL = "CREATE SCHEMA public";
    private static final String SELECT_TABLE_SQL = "SELECT 1 FROM information_schema.tables WHERE table_schema='public' AND table_name=?";

    /// Generous enough that no test deadlocks waiting for a connection while holding another, small enough to keep the socket count irrelevant.
    private static final int MAX_POOL_SIZE = 16;

    /// The test class using this instance, or `null` while no test class is using it. [#beforeAll] claims it ahead of the Postgres start, so that two
    /// classes calling [#beforeAll] at once cannot both start a Postgres.
    private final AtomicReference<@Nullable Class<?>> owner = new AtomicReference<>();
    private @Nullable EmbeddedPostgres postgres;
    private @Nullable HikariDataSource dataSource;

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        Class<?> testClass = context.getRequiredTestClass();
        Class<?> currentOwner = owner.compareAndExchange(null, testClass);
        checkState(currentOwner == null,
                   """
                   %s cannot use this EmbeddedPostgresExtension while %s is using it; register an EmbeddedPostgresExtension in a static field of \
                   each concrete test class""",
                   testClass.getName(),
                   currentOwner);
        // The extension picks the port, because zonky probes with a wildcard bind. A wildcard bind succeeds over a listener that already holds the port on
        // 127.0.0.1. Postgres then comes up on ::1 alone. Zonky's readiness check and every test connect to 127.0.0.1 and reach the process that holds the
        // port there, which accepts and never answers. See LoopbackPorts.
        EmbeddedPostgres startedPostgres = EmbeddedPostgres.builder()
                                                           .setPort(findFreeLoopbackPort())
                                                           .start();
        postgres = startedPostgres;
        var pool = new HikariDataSource();
        pool.setDataSource(startedPostgres.getPostgresDatabase());
        pool.setMaximumPoolSize(MAX_POOL_SIZE);
        pool.setPoolName(testClass.getName());
        dataSource = pool;
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        HikariDataSource pool = pool();
        cleanSchema(pool);
        // The schema every pooled connection was talking to has just been replaced; retiring them keeps the next test off connections whose server-side
        // prepared statements still reference the dropped objects.
        pool.getHikariPoolMXBean().softEvictConnections();
    }

    @SuppressWarnings("AssignmentToNull")
    @Override
    public void afterAll(ExtensionContext context) {
        // JUnit runs afterAll whether or not the class's beforeAll succeeded, so afterAll also runs for a class that beforeAll refused, while the owner's
        // Postgres is still running.
        if (owner.get() != context.getRequiredTestClass()) {
            return;
        }
        // The pool first: its connections outlive the server otherwise, and closing it afterwards would log a storm of failed evictions. Both are attempted
        // whatever either does, so a pool that fails to close cannot leave the postmaster running for the rest of the suite.
        closeSafelyIfNotNull(logger, dataSource, postgres);
        postgres = null;
        dataSource = null;
        owner.set(null);
    }

    public DataSource dataSource() {
        return pool();
    }

    public DataSourceFactory dataSourceFactory() {
        return () -> new CloseableDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return dataSource().getConnection();
            }

            @Override
            public void close() {
            }
        };
    }

    /// Executes `sql`, which may hold several statements separated by `;`.
    public void execute(String sql) {
        asUnchecked(() -> {
            try (Connection connection = dataSource().getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        });
    }

    /// Records `version` as the stored schema version of `domainName`, as a build that migrated the domain to it would.
    public void setSchemaVersion(String domainName, int version) {
        asUnchecked(() -> {
            try (Connection connection = dataSource().getConnection();
                 PreparedStatement statement = connection.prepareStatement(PersistenceDomainServiceImpl.UPDATE_VERSION_SQL)) {
                statement.setInt(1, version);
                statement.setString(2, domainName);
                checkState(statement.executeUpdate() == 1, "domain %s has no stored schema version", domainName);
            }
        });
    }

    /// @return `true` if [PersistenceDomainServiceImpl#META_TABLE] holds a version for `domainName`; `false` also when no domain has ever been initialised
    public boolean schemaVersionStored(String domainName) {
        if (!tableExists(PersistenceDomainServiceImpl.META_TABLE)) {
            return false;
        }
        return getAsUnchecked(() -> {
            try (Connection connection = dataSource().getConnection();
                 PreparedStatement statement = connection.prepareStatement(PersistenceDomainServiceImpl.SELECT_VERSION_SQL)) {
                statement.setString(1, domainName);
                try (ResultSet versions = statement.executeQuery()) {
                    return versions.next();
                }
            }
        });
    }

    /// @return `true` if the `public` schema holds a table named `tableName`
    public boolean tableExists(String tableName) {
        return getAsUnchecked(() -> {
            try (Connection connection = dataSource().getConnection();
                 PreparedStatement statement = connection.prepareStatement(SELECT_TABLE_SQL)) {
                statement.setString(1, tableName);
                try (ResultSet tables = statement.executeQuery()) {
                    return tables.next();
                }
            }
        });
    }

    private HikariDataSource pool() {
        checkState(dataSource != null, "Postgres data source is not initialised");
        return dataSource;
    }

    private static void cleanSchema(DataSource dataSource) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            statement.execute(DROP_SCHEMA_SQL);
            statement.execute(CREATE_SCHEMA_SQL);
        }
    }
}
