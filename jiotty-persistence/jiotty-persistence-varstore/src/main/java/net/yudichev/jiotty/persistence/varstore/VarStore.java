package net.yudichev.jiotty.persistence.varstore;

import com.google.common.base.Throwables;
import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.security.UndecryptableEnvelopeException;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

/// A key-value store.
public interface VarStore extends VarStoreWriter {
    /// Runs `updater`, then makes every change that `updater` requested, or no change at all. No other call on this store, or on another view of the same
    /// values, changes or returns a value between the start of `updater` and the last of the changes. A change can therefore depend on a value that `updater`
    /// read.
    ///
    /// @param updater requests the changes through the given [VarStoreTransaction]. The `updater` must return quickly, must not wait for another thread, and
    ///                must not call any [VarStore]. The [VarStoreTransaction] must not be used after `updater` returns. If `updater` throws, no change is made.
    /// @throws IllegalStateException if `updater` saves an encrypted value and the store was not configured with encryption. No change is made then.
    void update(Consumer<? super VarStoreTransaction> updater);

    /// Deletes every value held in this store's current scope: on a user-scoped view obtained from [#forUser], all of that user's values.
    ///
    /// @throws IllegalStateException if called on an unscoped multi-user store — scope to a user via [#forUser] first
    void clearAll();

    /// Lists every entry held in this store's current scope, for data export under GDPR Art. 15. A value encrypted at rest, which is a secret, is
    /// [redacted][ExportedEntry#redacted] and never decrypted. Keys are scope-relative, with any user-scope prefix stripped.
    ///
    /// The method reads the raw stored form. A secret that an earlier [#readValueEncrypted] decrypted into an in-memory cache is therefore reported as
    /// redacted, like every other secret, and secret values never leave the store through this method.
    ///
    /// @throws IllegalStateException if called on an unscoped multi-user store — scope to a user via [#forUser] first
    List<ExportedEntry> exportEntries();

    /// Returns the scope-relative key of every value held in this store's current scope whose key starts with `prefix`.
    ///
    /// @throws IllegalStateException if called on an unscoped multi-user store — scope to a user via [#forUser] first
    Set<String> keysStartingWith(String prefix);

    <T> Optional<T> readValue(TypeToken<T> type, String key);

    /// Reads a value written by [#saveValueEncrypted]. The stored value must be an encryption envelope; a value stored under this key in any other form is a
    /// broken invariant and is rejected rather than returned as plaintext.
    ///
    /// @throws UnreadableValueException if the stored envelope cannot be decrypted, or its plaintext cannot be read as `type`; a caller may recover from
    ///                                  it, for example by deleting the value
    /// @throws IllegalStateException    if the store was not configured with encryption, or the stored value is not an encryption envelope
    <T> Optional<T> readValueEncrypted(TypeToken<T> type, String key);

    /// Returns a user-scoped view of the store. Every view of one user sees the writes made through any other. In a multi-user store no view shares a key
    /// with the unscoped store; a single-user store takes the empty user id and returns itself.
    ///
    /// The returned store may not be re-scoped again via this method.
    VarStore forUser(String userId);

    default <T> Optional<T> readValue(Class<T> type, String key) {
        return readValue(TypeToken.of(type), key);
    }

    default <T> Optional<T> readValueEncrypted(Class<T> type, String key) {
        return readValueEncrypted(TypeToken.of(type), key);
    }

    /// An element of [#exportEntries()].
    ///
    /// @param key       the entry's scope-relative key
    /// @param redacted  `true` if the value is redacted, which a value stored encrypted at rest always is
    /// @param valueJson the value's JSON; `null` when the value is redacted, because a secret is never decrypted for export
    record ExportedEntry(String key, boolean redacted, @Nullable String valueJson) {
        public ExportedEntry {
            checkNotNull(key, "key");
            checkArgument(redacted == (valueJson == null), "valueJson must be present iff not redacted");
        }
    }

    /// A failure of [#readValueEncrypted] caused by the stored data: an envelope that the store's key cannot decrypt, or a plaintext that does not read as
    /// the requested type. The message names the key and carries no part of the plaintext.
    final class UnreadableValueException extends RuntimeException {
        /// @param cause the failure to decrypt, or `null` for a failure to parse the plaintext, since a parser's message quotes the plaintext
        private UnreadableValueException(String message, @Nullable Throwable cause) {
            super(checkNotNull(message), cause);
        }

        /// @param scopePrefix the text that starts the message, such as the user id in brackets and a space, or an empty string
        /// @param cause       the failure to decrypt
        static UnreadableValueException createUndecryptable(String scopePrefix, String key, UndecryptableEnvelopeException cause) {
            return new UnreadableValueException(scopePrefix + "encrypted value under '" + key + "' could not be decrypted", checkNotNull(cause));
        }

        /// Creates the exception with no cause, because a parser quotes the offending content in its message, and that content is the plaintext.
        ///
        /// @param scopePrefix  the text that starts the message, such as the user id in brackets and a space, or an empty string
        /// @param parseFailure the failure to parse the plaintext, of which only the root cause's class name goes into the message
        static UnreadableValueException createUnparseable(String scopePrefix, String key, TypeToken<?> type, Throwable parseFailure) {
            return new UnreadableValueException(scopePrefix + "encrypted value under '" + key + "' could not be read as " + type + ": "
                                                + Throwables.getRootCause(parseFailure).getClass().getSimpleName()
                                                + " (its content is withheld, being encrypted at rest)", null);
        }
    }
}
