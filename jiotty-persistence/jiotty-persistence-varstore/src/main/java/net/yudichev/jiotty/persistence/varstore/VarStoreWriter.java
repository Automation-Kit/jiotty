package net.yudichev.jiotty.persistence.varstore;

/// The operations that change single values of a key-value store.
public interface VarStoreWriter {
    void saveValue(String key, Object value);

    /// Persists `value` encrypted at rest. Callers must use [VarStore#readValueEncrypted] to read values written via this method.
    ///
    /// @throws IllegalStateException if the store was not configured with encryption. Inside a [VarStore#update], [VarStore#update] throws the exception, and
    ///                               this method returns normally.
    void saveValueEncrypted(String key, Object value);

    void clearValue(String key);
}
