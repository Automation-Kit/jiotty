package net.yudichev.jiotty.persistence.varstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;

/// A list of changes to the values of a [VarStore], in the order in which the argument of [#collect] requested them.
final class VarStoreChanges {
    /// Each element makes one change through the [VarStoreWriter] given to the element.
    private final List<Consumer<VarStoreWriter>> changeAppliers = new ArrayList<>(4);

    private VarStoreChanges() {
    }

    /// Runs `updater`, and collects the changes that `updater` requests through its argument. No [VarStore] is changed.
    ///
    /// @param store the source of the values that `updater` reads. The argument is data and no shared service: each user has a [VarStore] of their own.
    public static VarStoreChanges collect(Consumer<? super VarStoreTransaction> updater, VarStore store) {
        var changes = new VarStoreChanges();
        updater.accept(changes.new RecordingTransaction(store));
        return changes;
    }

    /// Makes the listed changes through `writer`.
    public void applyTo(VarStoreWriter writer) {
        changeAppliers.forEach(changeApplier -> changeApplier.accept(writer));
    }

    private final class RecordingTransaction implements VarStoreTransaction {
        private final VarStore store;

        private RecordingTransaction(VarStore store) {
            this.store = checkNotNull(store);
        }

        @Override
        public void saveValue(String key, Object value) {
            checkNotNull(key);
            checkNotNull(value);
            changeAppliers.add(writer -> writer.saveValue(key, value));
        }

        @Override
        public void saveValueEncrypted(String key, Object value) {
            checkNotNull(key);
            checkNotNull(value);
            changeAppliers.add(writer -> writer.saveValueEncrypted(key, value));
        }

        @Override
        public void clearValue(String key) {
            checkNotNull(key);
            changeAppliers.add(writer -> writer.clearValue(key));
        }

        @Override
        public <T> Optional<T> readValueEncrypted(Class<T> type, String key) {
            return store.readValueEncrypted(type, key);
        }
    }
}
