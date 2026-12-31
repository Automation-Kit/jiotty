package net.yudichev.jiotty.persistence.varstore;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableSet;
import com.google.common.reflect.TypeToken;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.lang.ThrowingSupplier;
import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import net.yudichev.jiotty.common.security.UndecryptableEnvelopeException;
import net.yudichev.jiotty.persistence.db.CloseableDataSource;
import net.yudichev.jiotty.persistence.db.SqlFailures;
import net.yudichev.jiotty.persistence.varstore.VarStore.UnreadableValueException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

/// The operations on the rows of one user, or on the rows that belong to no user. Every method must be called under the lifecycle lock of the [SqlVarStore]
/// that created the instance.
// JDBCPrepareStatementWithNonConstantString: SqlVarStore builds every statement from constants and a table name that the SqlVarStore constructor validates.
// UnknownGuard: the lock is a private field of a superclass of SqlVarStore, which IntelliJ cannot resolve from here.
@SuppressWarnings({"JDBCPrepareStatementWithNonConstantString", "UnknownGuard"})
final class SqlVarStoreOperations {
    private static final ObjectMapper OBJECT_MAPPER = VarStoreJson.COMPACT;
    private final Logger logger = LogManager.getLogger(getClass());
    private final CloseableDataSource dataSource;
    private final String userId;
    /// The text that starts the message of an [UnreadableValueException].
    private final String scopePrefix;
    private final String upsertSql;
    private final String deleteSql;
    private final String deleteAllSql;
    private final String selectAllSql;
    private final SchedulingExecutor executor;
    private final @Nullable EnvelopeEncryption encryption;
    /// The value of every row:
    /// - the key is the key of the row;
    /// - the value is a [Json] until the row is first read or saved, and then the object that was read or saved.
    @GuardedBy("SqlVarStore.lifecycleStateLock")
    private final Map<String, Object> valuesByKey = new HashMap<>();

    public SqlVarStoreOperations(CloseableDataSource dataSource, SchedulingExecutor executor, String userId,
                                 String upsertSql, String deleteSql, String deleteAllSql, String selectAllSql,
                                 @Nullable EnvelopeEncryption encryption) {
        this.dataSource = checkNotNull(dataSource);
        this.executor = checkNotNull(executor);
        this.userId = checkNotNull(userId);
        scopePrefix = "[" + userId + "] ";
        this.upsertSql = checkNotNull(upsertSql);
        this.deleteSql = checkNotNull(deleteSql);
        this.deleteAllSql = checkNotNull(deleteAllSql);
        this.selectAllSql = checkNotNull(selectAllSql);
        this.encryption = encryption;
    }

    public void loadAll() {
        runWithoutDatabaseMessage(() -> {
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement(selectAllSql)) {
                statement.setString(1, userId);
                try (var rs = statement.executeQuery()) {
                    while (rs.next()) {
                        valuesByKey.put(rs.getString(1), new Json(rs.getString(2)));
                    }
                }
            }
            logger.debug("[{}] Loaded {} entries", userId, valuesByKey.size());
        });
    }

    public void saveValue(String key, Object value) {
        write(new RowSave(key, value, UnaryOperator.identity()));
    }

    public void saveValueEncrypted(String key, Object value) {
        write(createEncryptedRowSave(key, value));
    }

    public void clearValue(String key) {
        write(new RowDeletion(key));
    }

    private void write(RowWrite rowWrite) {
        if (rowWrite.updateValue()) {
            executor.execute("writeRow", () -> runWithoutDatabaseMessage(() -> {
                try (var connection = dataSource.getConnection()) {
                    rowWrite.writeRow(connection);
                }
            }));
        }
    }

    /// Makes `changes`. The rows whose value changed are written in one database transaction.
    ///
    /// @throws IllegalStateException if `changes` saves an encrypted value and the store was not configured with encryption. No change is made then.
    public void update(VarStoreChanges changes) {
        // Lists every row before the first change to valuesByKey, so a change that is rejected leaves valuesByKey as it is.
        var rowWrites = new ArrayList<RowWrite>();
        changes.applyTo(new VarStoreWriter() {
            @Override
            public void saveValue(String key, Object value) {
                rowWrites.add(new RowSave(key, value, UnaryOperator.identity()));
            }

            @Override
            public void saveValueEncrypted(String key, Object value) {
                rowWrites.add(createEncryptedRowSave(key, value));
            }

            @Override
            public void clearValue(String key) {
                rowWrites.add(new RowDeletion(key));
            }
        });
        // Applies each write to valuesByKey, and keeps in the list the writes that changed a value.
        rowWrites.removeIf(rowWrite -> !rowWrite.updateValue());
        if (!rowWrites.isEmpty()) {
            executor.execute("writeRows", () -> runWithoutDatabaseMessage(() -> writeRows(rowWrites)));
        }
    }

    private RowSave createEncryptedRowSave(String key, Object value) {
        EnvelopeEncryption enc = requireEncryption();
        return new RowSave(key, value, plaintextJson -> enc.encrypt(VarStoreAad.of(userId, key), plaintextJson));
    }

    private void writeRows(List<RowWrite> rowWrites) throws SQLException {
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            for (RowWrite rowWrite : rowWrites) {
                rowWrite.writeRow(connection);
            }
            // If a write throws before the commit, closing the connection makes the connection pool roll the transaction back. The pool also restores
            // auto-commit.
            connection.commit();
        }
    }

    public void clearAll() {
        valuesByKey.clear();
        executor.execute("clearAll", () -> runWithoutDatabaseMessage(() -> {
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement(deleteAllSql)) {
                statement.setString(1, userId);
                int rows = statement.executeUpdate();
                logger.debug("[{}] Cleared all {} entries", userId, rows);
            }
        }));
    }

    /// Reads the raw stored form of every row in this scope straight from the database, because the values in memory include decrypted objects for keys read
    /// through [#readValueEncrypted]. The method classifies each value by its envelope sigil. A secret is reported as redacted and never decrypted.
    public List<VarStore.ExportedEntry> exportEntries() {
        return getWithoutDatabaseMessage(() -> {
            try (var connection = dataSource.getConnection();
                 var statement = connection.prepareStatement(selectAllSql)) {
                statement.setString(1, userId);
                try (var rs = statement.executeQuery()) {
                    var entries = new ArrayList<VarStore.ExportedEntry>();
                    while (rs.next()) {
                        String key = rs.getString(1);
                        String storedValue = rs.getString(2);
                        entries.add(EnvelopeEncryption.isEnvelope(storedValue)
                                    ? new VarStore.ExportedEntry(key, true, null)
                                    : new VarStore.ExportedEntry(key, false, storedValue));
                    }
                    return entries;
                }
            }
        });
    }

    /// Gets the result of `action`, replacing an [SQLException] that it throws with the result of [SqlFailures#withoutDatabaseMessage].
    ///
    /// @param <T> the type of the result of `action`
    private static <T> T getWithoutDatabaseMessage(ThrowingSupplier<T, SQLException> action) {
        try {
            return action.get();
        } catch (SQLException e) {
            throw SqlFailures.withoutDatabaseMessage(e);
        }
    }

    /// Reads the keys from memory. [#loadAll] puts the key of every row of this scope there, and every later save or deletion updates the keys in memory.
    ///
    /// @return the keys of this scope that start with `prefix`
    public Set<String> keysStartingWith(String prefix) {
        var keys = ImmutableSet.<String>builder();
        for (String key : valuesByKey.keySet()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        return keys.build();
    }

    @SuppressWarnings("unchecked")
    public <T> Optional<T> readValue(TypeToken<T> type, String key) {
        return Optional.ofNullable((T) valuesByKey.computeIfPresent(key, (_, v) -> {
            if (v instanceof Json(var json)) {
                return deserialise(type, json);
            }
            return v;
        }));
    }

    @SuppressWarnings("unchecked")
    public <T> Optional<T> readValueEncrypted(TypeToken<T> type, String key) {
        EnvelopeEncryption enc = requireEncryption();
        return Optional.ofNullable((T) valuesByKey.computeIfPresent(key, (k, v) -> {
            if (v instanceof Json(var json)) {
                checkState(EnvelopeEncryption.isEnvelope(json),
                           "[%s] value under '%s' read via readValueEncrypted is not an encryption envelope", userId, k);
                String plaintext;
                try {
                    plaintext = enc.decrypt(VarStoreAad.of(userId, k), json);
                } catch (UndecryptableEnvelopeException e) {
                    throw UnreadableValueException.createUndecryptable(scopePrefix, k, e);
                }
                return deserialiseSecret(type, k, plaintext);
            }
            return v;
        }));
    }

    /// Runs `action`, replacing an [SQLException] that it throws with the result of [SqlFailures#withoutDatabaseMessage].
    private static void runWithoutDatabaseMessage(SqlAction action) {
        try {
            action.run();
        } catch (SQLException e) {
            throw SqlFailures.withoutDatabaseMessage(e);
        }
    }

    private static Object deserialise(TypeToken<?> type, String json) {
        return getAsUnchecked(() -> {
            JavaType javaType = OBJECT_MAPPER.constructType(type.getType());
            return OBJECT_MAPPER.readerFor(javaType).readValue(json);
        });
    }

    /// Deserialises a decrypted value, replacing any failure with one that carries no part of the plaintext.
    ///
    /// Jackson quotes the offending content in its exception message. That content is whatever the caller chose to encrypt, such as a token. The
    /// message travels into log lines and admin-alert descriptions. A value stored through [#saveValueEncrypted] is encrypted at rest and reported as
    /// redacted by [VarStore#exportEntries], so the value reaches neither. A stored value that fails to parse must keep that guarantee.
    ///
    /// The replacement failure names the key, the expected type and the original failure's class, which an operator needs to act. The replacement drops the
    /// cause, whose message holds the plaintext.
    private Object deserialiseSecret(TypeToken<?> type, String key, String json) {
        try {
            return deserialise(type, json);
        } catch (RuntimeException e) {
            throw UnreadableValueException.createUnparseable(scopePrefix, key, type, e);
        }
    }

    private EnvelopeEncryption requireEncryption() {
        checkState(encryption != null, "VarStore not configured with encryption");
        return encryption;
    }

    private record Json(String json) {}

    /// Work on the database that returns nothing, for [#runWithoutDatabaseMessage].
    private interface SqlAction {
        void run() throws SQLException;
    }

    /// The insertion, update or deletion of one row.
    private interface RowWrite {
        /// Makes the change to the value in memory.
        ///
        /// @return `true` if the value of the row changed. If the value is unchanged, [#writeRow] is not needed.
        boolean updateValue();

        /// Makes the change in the database.
        void writeRow(Connection connection) throws SQLException;
    }

    private final class RowSave implements RowWrite {
        private final String key;
        private final Object value;
        private final UnaryOperator<String> jsonEncoder;

        /// @param jsonEncoder converts the JSON of `value` to the text that the row stores
        public RowSave(String key, Object value, UnaryOperator<String> jsonEncoder) {
            this.key = checkNotNull(key);
            this.value = checkNotNull(value);
            this.jsonEncoder = checkNotNull(jsonEncoder);
        }

        @Override
        public boolean updateValue() {
            boolean changed = !value.equals(valuesByKey.put(key, value));
            if (!changed) {
                logger.debug("[{}] Skip persisting {} as it's unchanged", userId, key);
            }
            return changed;
        }

        @Override
        public void writeRow(Connection connection) throws SQLException {
            var now = Timestamp.from(Instant.now());
            String storedValue = jsonEncoder.apply(getAsUnchecked(() -> OBJECT_MAPPER.writeValueAsString(value)));
            try (var statement = connection.prepareStatement(upsertSql)) {
                statement.setString(1, userId);
                statement.setString(2, key);
                statement.setString(3, storedValue);
                statement.setTimestamp(4, now);
                statement.setTimestamp(5, now);
                statement.setTimestamp(6, now);
                statement.executeUpdate();
            }
            logger.debug("[{}] Saved {}", userId, key);
        }
    }

    private final class RowDeletion implements RowWrite {
        private final String key;

        public RowDeletion(String key) {
            this.key = checkNotNull(key);
        }

        @Override
        public boolean updateValue() {
            boolean changed = valuesByKey.remove(key) != null;
            if (!changed) {
                logger.debug("[{}] Skip clearing {} as it's absent", userId, key);
            }
            return changed;
        }

        @Override
        public void writeRow(Connection connection) throws SQLException {
            try (var statement = connection.prepareStatement(deleteSql)) {
                statement.setString(1, userId);
                statement.setString(2, key);
                statement.executeUpdate();
            }
            logger.debug("[{}] Cleared {}", userId, key);
        }
    }
}
