package net.yudichev.jiotty.persistence.varstore;

import java.util.Optional;

/// The operations that one update of a key-value store can make: changes that take effect together, and reads on which the changes can depend.
public interface VarStoreTransaction extends VarStoreWriter {
    /// Reads a value written by [VarStore#saveValueEncrypted].
    ///
    /// @return the value that was stored under `key` when the [VarStore#update] began, without any change made through this [VarStoreTransaction]
    /// @throws VarStore.UnreadableValueException if the stored envelope cannot be decrypted, or its plaintext cannot be read as `type`
    /// @throws IllegalStateException             if the store was not configured with encryption, or the stored value is not an encryption envelope
    <T> Optional<T> readValueEncrypted(Class<T> type, String key);
}
