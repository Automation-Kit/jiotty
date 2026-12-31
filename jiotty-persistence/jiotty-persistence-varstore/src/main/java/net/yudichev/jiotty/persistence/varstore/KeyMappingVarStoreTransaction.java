package net.yudichev.jiotty.persistence.varstore;

import java.util.Optional;
import java.util.function.UnaryOperator;

import static com.google.common.base.Preconditions.checkNotNull;

/// A [VarStoreTransaction] that makes each call on another [VarStoreTransaction], under a key derived from the given key.
final class KeyMappingVarStoreTransaction implements VarStoreTransaction {
    private final VarStoreTransaction delegate;
    private final UnaryOperator<String> keyMapper;

    public KeyMappingVarStoreTransaction(VarStoreTransaction delegate, UnaryOperator<String> keyMapper) {
        this.delegate = checkNotNull(delegate);
        this.keyMapper = checkNotNull(keyMapper);
    }

    @Override
    public void saveValue(String key, Object value) {
        delegate.saveValue(keyMapper.apply(key), value);
    }

    @Override
    public void saveValueEncrypted(String key, Object value) {
        delegate.saveValueEncrypted(keyMapper.apply(key), value);
    }

    @Override
    public void clearValue(String key) {
        delegate.clearValue(keyMapper.apply(key));
    }

    @Override
    public <T> Optional<T> readValueEncrypted(Class<T> type, String key) {
        return delegate.readValueEncrypted(type, keyMapper.apply(key));
    }
}
