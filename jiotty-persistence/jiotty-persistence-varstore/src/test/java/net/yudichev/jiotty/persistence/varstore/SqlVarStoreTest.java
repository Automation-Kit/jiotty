package net.yudichev.jiotty.persistence.varstore;

import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.async.ExecutorFactoryImpl;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import net.yudichev.jiotty.common.security.UndecryptableEnvelopeException;
import net.yudichev.jiotty.persistence.test.EmbeddedPostgresExtension;
import net.yudichev.jiotty.persistence.varstore.VarStore.UnreadableValueException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.persistence.varstore.VarStoreUpdateAssertions.assertAConcurrentSaveWaitsForTheUpdate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SqlVarStoreTest {
    private static final String TABLE_NAME = "var_store";
    /// A value that the message of a database error quotes, as the stored value of a row.
    private static final String ROW_VALUE = "u-row-7f3a";
    @RegisterExtension
    private static final EmbeddedPostgresExtension postgres = new EmbeddedPostgresExtension();

    /// Completed with the first failure that a task throws on the executor of a [SqlVarStore] that [#startVarStore()] started.
    private final CompletableFuture<Throwable> taskFailure = new CompletableFuture<>();
    @Mock
    private EnvelopeEncryption encryption;

    private SqlVarStore varStore;
    private boolean singleUser;
    private Optional<EnvelopeEncryption> configuredEncryption = Optional.empty();

    @AfterEach
    void tearDown() {
        if (varStore != null) {
            varStore.stop();
        }
    }

    @Test
    void savesAndReadsValue() {
        startVarStore();
        varStore.saveValue("key1", "hello");
        flushExecutor();

        assertThat(varStore.readValue(String.class, "key1")).contains("hello");
    }

    /// A write that the database rejects fails on the executor of [SqlVarStore]. The message of the database error quotes the rejected row, and the
    /// failure that the executor reports carries the SQLState and not the row's value.
    @Test
    void writeRejectedByTheDatabase_reportsAFailureCarryingTheSqlStateAlone() {
        startVarStore();
        postgres.execute("ALTER TABLE " + TABLE_NAME + " ADD CONSTRAINT value_rejected CHECK (value <> '\"" + ROW_VALUE + "\"')");

        varStore.saveValue("key1", ROW_VALUE);

        assertThat(taskFailure).succeedsWithin(Duration.ofSeconds(10)).satisfies(failure -> assertCarriesSqlStateAlone(failure, "23514"));
    }

    static Stream<Arguments> deleteRejectedByTheDatabase_reportsAFailureCarryingTheSqlStateAlone() {
        return Stream.of(arguments(named("clearValue", (Consumer<VarStore>) userVarStore -> userVarStore.clearValue("key1"))),
                         arguments(named("clearAll", (Consumer<VarStore>) VarStore::clearAll)));
    }

    /// A delete that the database rejects fails on the executor of [SqlVarStore]. The message of the database error quotes the rejected row, and the
    /// failure that the executor reports carries the SQLState and not the row's value.
    @ParameterizedTest
    @MethodSource
    void deleteRejectedByTheDatabase_reportsAFailureCarryingTheSqlStateAlone(Consumer<VarStore> delete) {
        startVarStore();
        VarStore userVarStore = varStore.forUser("alice");
        userVarStore.saveValue("key1", ROW_VALUE);
        flushExecutor();
        String rejectDeletesSql = """
                                  CREATE FUNCTION reject_delete() RETURNS trigger LANGUAGE plpgsql AS $$
                                  BEGIN
                                      RAISE EXCEPTION 'rejected row %%', OLD.value;
                                  END $$;
                                  CREATE TRIGGER delete_rejected BEFORE DELETE ON %s FOR EACH ROW EXECUTE FUNCTION reject_delete();""".formatted(TABLE_NAME);
        postgres.execute(rejectDeletesSql);

        delete.accept(userVarStore);

        assertThat(taskFailure).succeedsWithin(Duration.ofSeconds(10)).satisfies(failure -> assertCarriesSqlStateAlone(failure, "P0001"));
    }

    /// An export whose read the database rejects fails. The message of the database error quotes a row's value, and the failure carries the SQLState and
    /// not that value.
    @Test
    void exportRejectedByTheDatabase_failsCarryingTheSqlStateAlone() {
        startVarStore();
        VarStore userVarStore = varStore.forUser("alice");
        userVarStore.saveValue("key1", ROW_VALUE);
        flushExecutor();
        rejectReadsOfStoredValues();

        assertThatThrownBy(userVarStore::exportEntries).satisfies(failure -> assertCarriesSqlStateAlone(failure, "22P02"));
    }

    /// Loading a user's rows, which the first [SqlVarStore#forUser] for that user does, fails when the database rejects the read. The message of the
    /// database error quotes a row's value, and the failure carries the SQLState and not that value.
    @Test
    void loadRejectedByTheDatabase_failsCarryingTheSqlStateAlone() {
        startVarStore();
        insertRawValue("alice", "key1", '"' + ROW_VALUE + '"');
        rejectReadsOfStoredValues();

        assertThatThrownBy(() -> varStore.forUser("alice")).satisfies(failure -> assertCarriesSqlStateAlone(failure, "22P02"));
    }

    @Test
    void saveOverwritesExistingValue() {
        startVarStore();
        varStore.saveValue("key1", "first");
        flushExecutor();
        varStore.saveValue("key1", "second");
        flushExecutor();

        assertThat(varStore.readValue(String.class, "key1")).contains("second");
    }

    @Test
    void clearValueRemovesExistingValue() {
        startVarStore();
        varStore.saveValue("key1", "hello");
        flushExecutor();

        varStore.clearValue("key1");
        flushExecutor();

        varStore.stop();
        startVarStore();

        assertThat(varStore.readValue(String.class, "key1")).isEmpty();
    }

    @Test
    void readMissingKeyReturnsEmpty() {
        startVarStore();
        assertThat(varStore.readValue(String.class, "nonexistent")).isEmpty();
    }

    @Test
    void multiUserScopingIsIndependent() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        VarStore bob = varStore.forUser("bob");

        alice.saveValue("colour", "red");
        bob.saveValue("colour", "blue");
        flushExecutor();

        assertThat(alice.readValue(String.class, "colour")).contains("red");
        assertThat(bob.readValue(String.class, "colour")).contains("blue");
        assertThat(varStore.readValue(String.class, "colour")).isEmpty();
    }

    @Test
    void clearValueOnScopedStoreDoesNotAffectOtherUsers() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        VarStore bob = varStore.forUser("bob");

        alice.saveValue("colour", "red");
        bob.saveValue("colour", "blue");
        flushExecutor();

        alice.clearValue("colour");
        flushExecutor();

        assertThat(alice.readValue(String.class, "colour")).isEmpty();
        assertThat(bob.readValue(String.class, "colour")).contains("blue");
    }

    /// A component that holds a user's view for the user's whole session must not keep reading a credential that another component has deleted.
    @Test
    void aValueClearedThroughOneViewOfAUserIsGoneFromEveryOtherView() {
        startVarStore();
        VarStore heldView = varStore.forUser("alice");
        heldView.saveValue("token", "t1");
        flushExecutor();

        varStore.forUser("alice").clearValue("token");
        flushExecutor();

        assertThat(heldView.readValue(String.class, "token")).isEmpty();
    }

    @Test
    void aValueSavedThroughOneViewOfAUserIsReadThroughEveryOtherView() {
        startVarStore();
        VarStore heldView = varStore.forUser("alice");

        varStore.forUser("alice").saveValue("token", "t2");
        flushExecutor();

        assertThat(heldView.readValue(String.class, "token")).contains("t2");
    }

    @Test
    void anUnscopedKeyShapedLikeAUsersKeyIsNotThatUsersKey() {
        startVarStore();
        varStore.saveValue("alice.colour", "red");
        flushExecutor();

        assertThat(varStore.forUser("alice").readValue(String.class, "colour")).isEmpty();
    }

    @Test
    void clearAllOnScopedStoreRemovesAllUserKeysButLeavesOtherUsers() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        VarStore bob = varStore.forUser("bob");

        alice.saveValue("colour", "red");
        alice.saveValue("shape", "square");
        bob.saveValue("colour", "blue");
        flushExecutor();

        alice.clearAll();
        flushExecutor();

        varStore.stop();
        startVarStore();

        VarStore aliceReloaded = varStore.forUser("alice");
        assertThat(aliceReloaded.readValue(String.class, "colour")).isEmpty();
        assertThat(aliceReloaded.readValue(String.class, "shape")).isEmpty();
        assertThat(varStore.forUser("bob").readValue(String.class, "colour")).contains("blue");
    }

    @Test
    void clearAllOnUnscopedMultiUserStoreThrows() {
        startVarStore();
        assertThatThrownBy(() -> varStore.clearAll())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void clearAllOnSingleUserStoreRemovesAllValues() {
        singleUser = true;
        startVarStore();
        varStore.saveValue("key1", "hello");
        varStore.saveValue("key2", "world");
        flushExecutor();

        varStore.clearAll();
        flushExecutor();

        varStore.stop();
        startVarStore();

        assertThat(varStore.readValue(String.class, "key1")).isEmpty();
        assertThat(varStore.readValue(String.class, "key2")).isEmpty();
    }

    @Test
    void singleUserForUserReturnsThis() {
        singleUser = true;
        startVarStore();

        VarStore scoped = varStore.forUser("");
        assertThat(scoped).isSameAs(varStore);
    }

    @Test
    void singleUserRejectsNonEmptyUserId() {
        singleUser = true;
        startVarStore();

        assertThatThrownBy(() -> varStore.forUser("someone"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void forUserOnAlreadyScopedStoreThrows() {
        startVarStore();
        VarStore scoped = varStore.forUser("alice");

        assertThatThrownBy(() -> scoped.forUser("bob"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void userIdWithDotRejected() {
        startVarStore();
        assertThatThrownBy(() -> varStore.forUser("user.name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dots");
    }

    @Test
    void saveOnStoppedStoreThrows() {
        startVarStore();
        varStore.stop();
        assertThatThrownBy(() -> varStore.saveValue("key", "value"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readOnStoppedStoreThrows() {
        startVarStore();
        varStore.stop();
        assertThatThrownBy(() -> varStore.readValue(String.class, "key"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void complexTypesWithTypeToken() {
        startVarStore();
        varStore.saveValue("list", List.of("a", "b", "c"));
        varStore.saveValue("map", Map.of("x", 1, "y", 2));
        flushExecutor();

        assertThat(varStore.readValue(new TypeToken<List<String>>() {}, "list")).contains(List.of("a", "b", "c"));
        assertThat(varStore.readValue(new TypeToken<Map<String, Integer>>() {}, "map")).contains(Map.of("x", 1, "y", 2));
    }

    @Test
    void timestampsAreSet() {
        startVarStore();
        varStore.saveValue("ts_key", "value");
        flushExecutor();

        var timestamps = readTimestamps();
        assertThat(timestamps.createTime()).isNotNull();
        assertThat(timestamps.updateTime()).isNotNull();
        assertThat(timestamps.createTime()).isEqualTo(timestamps.updateTime());
    }

    @Test
    void updateTimestampChangesOnOverwrite() {
        startVarStore();
        varStore.saveValue("ts_key", "first");
        flushExecutor();

        var firstTimestamps = readTimestamps();

        // small delay to ensure timestamp difference
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        varStore.saveValue("ts_key", "second");
        flushExecutor();

        var secondTimestamps = readTimestamps();
        assertThat(secondTimestamps.createTime()).isEqualTo(firstTimestamps.createTime());
        assertThat(secondTimestamps.updateTime()).isAfter(firstTimestamps.updateTime());
    }

    @Test
    void encryptedSaveInvokesEncryptAndStoresResult() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.encrypt(eq(VarStoreAad.of("", "token")), any())).thenReturn("ENC1$stubbed-ciphertext");
        startVarStore();

        varStore.saveValueEncrypted("token", "super-secret");
        flushExecutor();

        assertThat(readRawValue("", "token")).isEqualTo("ENC1$stubbed-ciphertext");
        verify(encryption).encrypt(VarStoreAad.of("", "token"), "\"super-secret\"");
    }

    @Test
    void encryptedReadInvokesDecryptOnEnvelope() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope")).thenReturn("\"decrypted-value\"");
        startVarStore();
        seedRawRowAndReload("", "token", "ENC1$stored-envelope");

        assertThat(varStore.readValueEncrypted(String.class, "token")).contains("decrypted-value");
        verify(encryption).decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope");
    }

    @Test
    void encryptedReadDecryptsOnceAcrossRepeatedReads() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope")).thenReturn("\"decrypted-value\"");
        startVarStore();
        seedRawRowAndReload("", "token", "ENC1$stored-envelope");

        assertThat(varStore.readValueEncrypted(String.class, "token")).contains("decrypted-value");
        assertThat(varStore.readValueEncrypted(String.class, "token")).contains("decrypted-value");
        // The decrypting collaborator is invoked once; a repeated read of the same key does not decrypt again.
        verify(encryption).decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope");
    }

    @Test
    void encryptedReadThatCannotBeDeserialisedKeepsThePlaintextOutOfTheFailure() {
        configuredEncryption = Optional.of(encryption);
        // A shape the caller's type no longer parses: Jackson quotes the offending content in its own message, and that message ends up in log lines and
        // admin-alert descriptions.
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope")).thenReturn("\"rf-super-secret-refresh-token\"");
        startVarStore();
        seedRawRowAndReload("", "token", "ENC1$stored-envelope");

        assertThatThrownBy(() -> varStore.readValueEncrypted(StoredToken.class, "token"))
                .isInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("token")
                .hasMessageContaining("MismatchedInputException")
                .hasNoCause()
                .hasMessageNotContaining("rf-super-secret-refresh-token");
    }

    @Test
    void encryptedReadThatCannotBeDecryptedThrowsUnreadableValue() {
        configuredEncryption = Optional.of(encryption);
        var decryptFailure = new UndecryptableEnvelopeException("tag mismatch");
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$stored-envelope")).thenThrow(decryptFailure);
        startVarStore();
        seedRawRowAndReload("", "token", "ENC1$stored-envelope");

        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "token"))
                .isInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("token")
                .hasCause(decryptFailure);
    }

    @Test
    void encryptedReadRejectsNonEnvelopeValue() {
        configuredEncryption = Optional.of(encryption);
        startVarStore();
        seedRawRowAndReload("", "legacy", "\"plaintext\"");

        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "legacy"))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("not an encryption envelope");
        verifyNoInteractions(encryption);
    }

    @Test
    void encryptedMethodsThrowWhenEncryptionNotConfigured() {
        startVarStore();

        assertThatThrownBy(() -> varStore.saveValueEncrypted("k", "v"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not configured with encryption");
        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "k"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not configured with encryption");
    }

    @Test
    void encryptedPerUserScopedStorePassesUserIdToEncryption() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.encrypt(eq(VarStoreAad.of("alice", "token")), any())).thenReturn("ENC1$alice");
        when(encryption.encrypt(eq(VarStoreAad.of("bob", "token")), any())).thenReturn("ENC1$bob");
        startVarStore();

        varStore.forUser("alice").saveValueEncrypted("token", "alice-secret");
        varStore.forUser("bob").saveValueEncrypted("token", "bob-secret");
        flushExecutor();

        assertThat(readRawValue("alice", "token")).isEqualTo("ENC1$alice");
        assertThat(readRawValue("bob", "token")).isEqualTo("ENC1$bob");
        verify(encryption).encrypt(VarStoreAad.of("alice", "token"), "\"alice-secret\"");
        verify(encryption).encrypt(VarStoreAad.of("bob", "token"), "\"bob-secret\"");
    }

    @Test
    void exportEntriesReturnsPlainValuesVerbatimAndRedactsEncryptedSecrets() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.encrypt(eq(VarStoreAad.of("alice", "secret")), any())).thenReturn("ENC1$cipher");
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("colour", "red");
        alice.saveValueEncrypted("secret", "super-secret");
        flushExecutor();

        assertThat(alice.exportEntries()).containsExactlyInAnyOrder(
                new VarStore.ExportedEntry("colour", false, "\"red\""),
                new VarStore.ExportedEntry("secret", true, null));
    }

    @Test
    void exportEntriesRedactsSecretEvenAfterItHasBeenDecryptedIntoTheCache() {
        configuredEncryption = Optional.of(encryption);
        when(encryption.decrypt(VarStoreAad.of("alice", "secret"), "ENC1$envelope")).thenReturn("\"plaintext\"");
        startVarStore();
        seedRawRowAndReload("alice", "secret", "ENC1$envelope");
        VarStore alice = varStore.forUser("alice");
        // Decrypt the secret, which caches the plaintext object in memory.
        assertThat(alice.readValueEncrypted(String.class, "secret")).contains("plaintext");

        // The export must still redact it: it reads the raw stored form, not the decrypted cache, so a secret can never leak through export.
        assertThat(alice.exportEntries()).containsExactly(new VarStore.ExportedEntry("secret", true, null));
    }

    @Test
    void exportEntriesScopedToUserExcludesOtherUsers() {
        startVarStore();
        varStore.forUser("alice").saveValue("colour", "red");
        varStore.forUser("bob").saveValue("colour", "blue");
        flushExecutor();

        assertThat(varStore.forUser("alice").exportEntries()).containsExactly(new VarStore.ExportedEntry("colour", false, "\"red\""));
    }

    @Test
    void exportEntriesOnUnscopedMultiUserStoreThrows() {
        startVarStore();
        assertThatThrownBy(() -> varStore.exportEntries()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void exportEntriesOnSingleUserStoreReturnsAllEntries() {
        singleUser = true;
        startVarStore();
        varStore.saveValue("a", "1");
        varStore.saveValue("b", "two");
        flushExecutor();

        assertThat(varStore.exportEntries()).containsExactlyInAnyOrder(
                new VarStore.ExportedEntry("a", false, "\"1\""),
                new VarStore.ExportedEntry("b", false, "\"two\""));
    }

    @Test
    void keysStartingWithListsTheUsersMatchingKeysWithTheirPrefixTakenLiterally() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("token_a", "1");
        alice.saveValue("token_b", "2");
        alice.saveValue("tokenXc", "3");
        alice.saveValue("colour", "red");
        varStore.forUser("bob").saveValue("token_d", "4");
        flushExecutor();

        assertThat(alice.keysStartingWith("token_")).containsExactlyInAnyOrder("token_a", "token_b");
    }

    @Test
    void keysStartingWithFollowsClearsAndSurvivesAReload() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("token_a", "1");
        alice.saveValue("token_b", "2");
        flushExecutor();
        alice.clearValue("token_a");
        flushExecutor();

        varStore.stop();
        startVarStore();

        assertThat(varStore.forUser("alice").keysStartingWith("token_")).containsExactly("token_b");
    }

    @Test
    void keysStartingWithOnUnscopedMultiUserStoreThrows() {
        startVarStore();
        assertThatThrownBy(() -> varStore.keysStartingWith("")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void keysStartingWithOnSingleUserStoreListsItsMatchingKeys() {
        singleUser = true;
        startVarStore();
        varStore.saveValue("token_a", "1");
        varStore.saveValue("colour", "red");
        flushExecutor();

        assertThat(varStore.keysStartingWith("token_")).containsExactly("token_a");
    }

    /// A row holding the numeric form is on disk in every deployment, so the read path has to load it.
    @Test
    void readsARowHoldingATemporalValueInTheLegacyNumericForm() {
        startVarStore();
        seedRawRowAndReload("", "since", "1787832000.000000000");

        assertThat(varStore.readValue(Instant.class, "since")).contains(Instant.parse("2026-08-27T12:00:00Z"));
    }


    /// What a data subject reads in the Art. 15 archive, which reports the stored form verbatim.
    @Test
    void writesATemporalValueAsAnIsoString() {
        startVarStore();

        varStore.saveValue("since", Instant.parse("2026-08-27T12:00:00Z"));
        flushExecutor();

        assertThat(readRawValue("", "since")).isEqualTo("\"2026-08-27T12:00:00Z\"");
    }

    static Stream<Arguments> updateMakesEveryChange() {
        return Stream.of(arguments(named("the unscoped store", (UnaryOperator<VarStore>) store -> store), ""),
                         arguments(named("a user's view", (UnaryOperator<VarStore>) store -> store.forUser("alice")), "alice"));
    }

    @ParameterizedTest
    @MethodSource
    void updateMakesEveryChange(UnaryOperator<VarStore> scope, String userId) {
        configuredEncryption = Optional.of(encryption);
        when(encryption.encrypt(VarStoreAad.of(userId, "token"), "\"secret\"")).thenReturn("ENC1$cipher");
        when(encryption.decrypt(VarStoreAad.of(userId, "token"), "ENC1$cipher")).thenReturn("\"secret\"");
        startVarStore();
        scope.apply(varStore).saveValue("owner", "alice");
        flushExecutor();

        scope.apply(varStore).update(writer -> {
            writer.saveValue("colour", "red");
            writer.saveValueEncrypted("token", "secret");
            writer.clearValue("owner");
        });

        assertHoldsTheUpdatedValues(scope.apply(varStore));
        varStore.stop();
        startVarStore();
        assertHoldsTheUpdatedValues(scope.apply(varStore));
    }

    private static void assertHoldsTheUpdatedValues(VarStore store) {
        assertThat(store.readValue(String.class, "colour")).contains("red");
        assertThat(store.readValueEncrypted(String.class, "token")).contains("secret");
        assertThat(store.readValue(String.class, "owner")).isEmpty();
    }

    /// The database accepts the first two writes of the update and rejects the third.
    @Test
    void updateRejectedByTheDatabase_writesNoRow() {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("owner", "alice");
        flushExecutor();
        postgres.execute("ALTER TABLE " + TABLE_NAME + " ADD CONSTRAINT value_rejected CHECK (value <> '\"" + ROW_VALUE + "\"')");

        alice.update(writer -> {
            writer.saveValue("colour", "red");
            writer.clearValue("owner");
            writer.saveValue("token", ROW_VALUE);
        });

        assertThat(taskFailure).succeedsWithin(Duration.ofSeconds(10)).satisfies(failure -> assertCarriesSqlStateAlone(failure, "23514"));
        assertThat(alice.exportEntries()).as("the stored rows").containsExactly(new VarStore.ExportedEntry("owner", false, "\"alice\""));

        alice.saveValue("shape", "square");
        flushExecutor();
        assertThat(readRawValue("alice", "shape")).as("a write that follows the rejected update").isEqualTo("\"square\"");
    }

    static Stream<Arguments> changesThatChangeNoValue_writeNoRow() {
        Consumer<VarStoreWriter> unchangingChanges = writer -> {
            writer.saveValue("ts_key", "value");
            writer.clearValue("absent");
        };
        return Stream.of(arguments(named("on the store", (Consumer<VarStore>) unchangingChanges::accept)),
                         arguments(named("in an update", (Consumer<VarStore>) store -> store.update(unchangingChanges))));
    }

    /// Saving the value that is already stored, and clearing a key that holds no value, write no row.
    @ParameterizedTest
    @MethodSource
    void changesThatChangeNoValue_writeNoRow(Consumer<VarStore> changes) {
        startVarStore();
        varStore.saveValue("ts_key", "value");
        flushExecutor();
        var timestamps = readTimestamps();

        changes.accept(varStore);
        flushExecutor();

        assertThat(readTimestamps()).isEqualTo(timestamps);
    }

    static Stream<Arguments> updateThatFails_changesNothing() {
        return Stream.of(arguments(named("the updater throws", (Consumer<VarStoreWriter>) _ -> {
                                       throw new IllegalStateException("rejected");
                                   }),
                                   "rejected"),
                         arguments(named("encryption is not configured", (Consumer<VarStoreWriter>) writer -> writer.saveValueEncrypted("token", "secret")),
                                   "not configured with encryption"));
    }

    @ParameterizedTest
    @MethodSource
    void updateThatFails_changesNothing(Consumer<VarStoreWriter> failingChange, String expectedMessage) {
        startVarStore();
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("owner", "alice");

        assertThatThrownBy(() -> alice.update(writer -> {
            writer.saveValue("colour", "red");
            writer.clearValue("owner");
            failingChange.accept(writer);
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining(expectedMessage);

        assertThat(alice.keysStartingWith("")).containsExactly("owner");
    }

    static Stream<UnaryOperator<VarStore>> aConcurrentSaveWaitsForAnUpdate() {
        return Stream.of(store -> store, store -> store.forUser("alice"));
    }

    @ParameterizedTest
    @MethodSource
    void aConcurrentSaveWaitsForAnUpdate(UnaryOperator<VarStore> scope) {
        configuredEncryption = Optional.of(encryption);
        when(encryption.encrypt(any(), any())).thenReturn("ENC1$cipher");
        startVarStore();

        assertAConcurrentSaveWaitsForTheUpdate(scope.apply(varStore));
    }

    private void startVarStore() {
        var taskExceptionHandlerRegistry = new ListenerBackedTaskExceptionHandlerRegistry();
        taskExceptionHandlerRegistry.addExceptionHandler((_, exception) -> taskFailure.complete(exception));
        var executorFactory = new ExecutorFactoryImpl(taskExceptionHandlerRegistry, Optional.empty());
        varStore = new SqlVarStore(postgres.dataSourceFactory(), executorFactory, TABLE_NAME, singleUser, configuredEncryption);
        varStore.start();
    }

    /// Puts a view in place of the table of [SqlVarStore]. The view casts each stored value to an integer. A read of a row whose value is not an integer
    /// then fails with a database error that quotes the value.
    private static void rejectReadsOfStoredValues() {
        String castingViewSql = """
                                ALTER TABLE %1$s RENAME TO %1$s_rows;
                                CREATE VIEW %1$s AS SELECT user_id, key, CAST(value AS integer)::text AS value FROM %1$s_rows;""".formatted(TABLE_NAME);
        postgres.execute(castingViewSql);
    }

    private static void assertCarriesSqlStateAlone(Throwable failure, String sqlState) {
        assertThat(humanReadableMessage(failure)).contains("SQLState " + sqlState).doesNotContain(ROW_VALUE);
    }

    /// Inserts a row directly via JDBC and restarts the var store so its cache picks up the seeded
    /// value. Requires the var store to be running beforehand so the table already exists.
    private void seedRawRowAndReload(String userId, String key, String rawValue) {
        insertRawValue(userId, key, rawValue);
        varStore.stop();
        startVarStore();
    }

    private void flushExecutor() {
        getAsUnchecked(() -> varStore.executor().submit(() -> {}).get(10, SECONDS));
    }

    private static String readRawValue(String userId, String key) {
        return getAsUnchecked(() -> {
            try (var connection = postgres.dataSource().getConnection();
                 var statement = connection.prepareStatement("SELECT value FROM " + TABLE_NAME + " WHERE user_id = ? AND key = ?")) {
                statement.setString(1, userId);
                statement.setString(2, key);
                try (var rs = statement.executeQuery()) {
                    assertThat(rs.next()).as("expected a row for user '%s' key '%s'", userId, key).isTrue();
                    return rs.getString(1);
                }
            }
        });
    }

    private static void insertRawValue(String userId, String key, String jsonValue) {
        getAsUnchecked(() -> {
            try (var connection = postgres.dataSource().getConnection();
                 var statement = connection.prepareStatement(
                         "INSERT INTO " + TABLE_NAME + " (user_id, key, value, create_time, update_time) VALUES (?, ?, ?, ?, ?)"
                         + " ON CONFLICT (user_id, key) DO UPDATE SET value = EXCLUDED.value")) {
                var now = Timestamp.from(Instant.now());
                statement.setString(1, userId);
                statement.setString(2, key);
                statement.setString(3, jsonValue);
                statement.setTimestamp(4, now);
                statement.setTimestamp(5, now);
                statement.executeUpdate();
            }
            return null;
        });
    }

    private static Timestamps readTimestamps() {
        return getAsUnchecked(() -> {
            try (var connection = postgres.dataSource().getConnection();
                 var statement = connection.prepareStatement(
                         "SELECT create_time, update_time FROM " + TABLE_NAME + " WHERE user_id = '' AND key = 'ts_key'")) {
                try (ResultSet rs = statement.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    return new Timestamps(rs.getTimestamp(1), rs.getTimestamp(2));
                }
            }
        });
    }

    private record Timestamps(Timestamp createTime, Timestamp updateTime) {}

    /// A record the seeded plaintext cannot be read as, so deserialisation fails with the value in Jackson's message.
    private record StoredToken(String clientId, String refreshToken) {}
}
