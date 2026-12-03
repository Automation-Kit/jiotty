package net.yudichev.jiotty.persistence.varstore;

import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import net.yudichev.jiotty.common.security.UndecryptableEnvelopeException;
import net.yudichev.jiotty.persistence.varstore.VarStore.UnreadableValueException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;

import static java.nio.file.Files.writeString;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FileVarStoreTest {
    private static final Instant WHEN = Instant.parse("2026-08-27T12:00:00Z");
    private static final String ISO_JSON = "\"2026-08-27T12:00:00Z\"";

    @Mock
    private EnvelopeEncryption encryption;

    @Test
    void encryptedReadDecryptsEnvelope(@TempDir Path tempDir) {
        when(encryption.encrypt(VarStoreAad.of("", "token"), "\"super-secret\"")).thenReturn("ENC1$cipher");
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$cipher")).thenReturn("\"super-secret\"");
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.of(encryption));

        varStore.saveValueEncrypted("token", "super-secret");

        assertThat(varStore.readValueEncrypted(String.class, "token")).contains("super-secret");
    }

    @Test
    void encryptedReadOfAbsentKeyIsEmpty(@TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.of(encryption));

        assertThat(varStore.readValueEncrypted(String.class, "absent")).isEmpty();
        verifyNoInteractions(encryption);
    }

    @Test
    void encryptedReadThatCannotBeDecryptedThrowsUnreadableValue(@TempDir Path tempDir) {
        var decryptFailure = new UndecryptableEnvelopeException("tag mismatch");
        when(encryption.encrypt(VarStoreAad.of("", "token"), "\"super-secret\"")).thenReturn("ENC1$cipher");
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$cipher")).thenThrow(decryptFailure);
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.of(encryption));
        varStore.saveValueEncrypted("token", "super-secret");

        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "token"))
                .isInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("token")
                .hasCause(decryptFailure);
    }

    @Test
    void encryptedReadThatCannotBeDeserialisedKeepsThePlaintextOutOfTheFailure(@TempDir Path tempDir) {
        when(encryption.encrypt(VarStoreAad.of("", "token"), "\"rf-super-secret-refresh-token\"")).thenReturn("ENC1$cipher");
        when(encryption.decrypt(VarStoreAad.of("", "token"), "ENC1$cipher")).thenReturn("\"rf-super-secret-refresh-token\"");
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.of(encryption));
        varStore.saveValueEncrypted("token", "rf-super-secret-refresh-token");

        assertThatThrownBy(() -> varStore.readValueEncrypted(Instant[].class, "token"))
                .isInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("token")
                .hasNoCause()
                .hasMessageNotContaining("rf-super-secret-refresh-token");
    }

    @ParameterizedTest
    @MethodSource
    void encryptedReadRejectsNonEnvelopeValue(Object storedValue, Class<?> type, @TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.of(encryption));

        varStore.saveValue("k", storedValue);

        assertThatThrownBy(() -> varStore.readValueEncrypted(type, "k"))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(UnreadableValueException.class)
                .hasMessageContaining("not an encryption envelope");
        verifyNoInteractions(encryption);
    }

    static Stream<Arguments> encryptedReadRejectsNonEnvelopeValue() {
        return Stream.of(arguments("plaintext", String.class),   // textual, but not an ENC1$ envelope
                         arguments(42, Integer.class));           // not even a textual node
    }

    /// A store file holding the numeric form is on disk, so the read path has to load it.
    @Test
    void readsAValueHoldingATemporalValueInTheLegacyNumericForm(@TempDir Path tempDir) {
        VarStore varStore = storeSeededWithLegacyInstant(tempDir);

        assertThat(varStore.readValue(Instant.class, "since")).contains(WHEN);
    }

    /// What a data subject reads in the Art. 15 archive, which reports the stored form verbatim.
    @Test
    void writesATemporalValueAsAnIsoString(@TempDir Path tempDir) {
        Path storeFile = tempDir.resolve("data.json");
        VarStore varStore = new FileVarStore(storeFile, true, Optional.empty());

        varStore.saveValue("since", WHEN);

        assertThat(varStore.exportEntries()).containsExactly(new VarStore.ExportedEntry("since", false, ISO_JSON));
    }

    private static VarStore storeSeededWithLegacyInstant(Path tempDir) {
        Path storeFile = tempDir.resolve("data.json");
        asUnchecked(() -> writeString(storeFile, "{\"since\":1787832000.000000000}"));
        return new FileVarStore(storeFile, true, Optional.empty());
    }

    @Test
    void keysStartingWithListsTheUsersMatchingKeysWithTheirPrefixTakenLiterally(@TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), false, Optional.empty());
        VarStore alice = varStore.forUser("alice");
        alice.saveValue("token_a", "1");
        alice.saveValue("token_b", "2");
        alice.saveValue("tokenXc", "3");
        alice.saveValue("colour", "red");
        varStore.forUser("bob").saveValue("token_d", "4");

        assertThat(alice.keysStartingWith("token_")).containsExactlyInAnyOrder("token_a", "token_b");
    }

    /// A user's key is stored as `<userId>.<key>`, so an unscoped key holding a dot would read and write that user's value.
    @Test
    void anUnscopedKeyWithADotIsRefusedByAMultiUserStore(@TempDir Path tempDir) {
        var varStore = new FileVarStore(tempDir.resolve("data.json"), false, Optional.of(encryption));
        varStore.forUser("alice").saveValue("colour", "red");

        assertThatThrownBy(() -> varStore.saveValue("alice.colour", "blue")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> varStore.saveValueEncrypted("alice.colour", "blue")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> varStore.readValue(String.class, "alice.colour")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "alice.colour")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> varStore.clearValue("alice.colour")).isInstanceOf(IllegalArgumentException.class);
        assertThat(varStore.forUser("alice").readValue(String.class, "colour")).contains("red");
        verifyNoInteractions(encryption);
    }

    @Test
    void anUnscopedKeyAndAUsersKeyOfTheSameNameHoldSeparateValues(@TempDir Path tempDir) {
        var varStore = new FileVarStore(tempDir.resolve("data.json"), false, Optional.empty());

        varStore.saveValue("colour", "red");
        varStore.forUser("alice").saveValue("colour", "blue");

        assertThat(varStore.readValue(String.class, "colour")).contains("red");
        assertThat(varStore.forUser("alice").readValue(String.class, "colour")).contains("blue");
    }

    @Test
    void aSingleUserStoreAcceptsAKeyWithADot(@TempDir Path tempDir) {
        var varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.empty());

        varStore.saveValue("oauth.token", "t");

        assertThat(varStore.readValue(String.class, "oauth.token")).contains("t");
    }

    @Test
    void keysStartingWithOnUnscopedMultiUserStoreThrows(@TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), false, Optional.empty());

        assertThatThrownBy(() -> varStore.keysStartingWith("")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void keysStartingWithOnSingleUserStoreListsItsMatchingKeys(@TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.empty());
        varStore.saveValue("token_a", "1");
        varStore.saveValue("colour", "red");

        assertThat(varStore.keysStartingWith("token_")).containsExactly("token_a");
    }

    @Test
    void readValueEncryptedThrowsWhenEncryptionNotConfigured(@TempDir Path tempDir) {
        VarStore varStore = new FileVarStore(tempDir.resolve("data.json"), true, Optional.empty());

        assertThatThrownBy(() -> varStore.readValueEncrypted(String.class, "any"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not configured with encryption");
        verifyNoInteractions(encryption);
    }
}
