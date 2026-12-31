package net.yudichev.jiotty.persistence.varstore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableSet;
import com.google.common.reflect.TypeToken;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

/// In-memory [VarStore] test double.
public final class InMemoryVarStore implements PrefixClearableVarStore {
    private static final ObjectMapper mapper = VarStoreJson.INDENTED;

    // Every field that holds state is final, because a Mockito spy of this store copies the fields. The spy and this store then share the state.

    /// Integration tests share this store across executor threads.
    private final Object lock = new Object();
    /// Every stored value:
    /// - the key is the full key of the value, with any user prefix;
    /// - the value is the stored form, which is JSON or an encryption envelope.
    @GuardedBy("lock")
    private final Map<String, String> serialisedValuesByKey = new HashMap<>();
    /// The failure for the next [#clearValue], or `null` if the next [#clearValue] succeeds.
    private final AtomicReference<@Nullable RuntimeException> nextClearFailure = new AtomicReference<>();
    /// The failure for the next [#saveValue] or [#saveValueEncrypted], or `null` if the next such call succeeds.
    private final AtomicReference<@Nullable RuntimeException> nextSaveFailure = new AtomicReference<>();

    /// Makes the next [#clearValue] of any key throw `failure` and leave the value stored. The next [#clearValue] can be a call on this store, on a user's view
    /// of this store or on the [VarStoreTransaction] of an [#update].
    public void failNextClearWith(RuntimeException failure) {
        nextClearFailure.set(checkNotNull(failure));
    }

    /// Makes the next [#saveValue] or [#saveValueEncrypted] of any key throw `failure` and leave the earlier value stored. That next save can be a call on
    /// this store, on a user's view of this store or on the [VarStoreTransaction] of an [#update].
    public void failNextSaveWith(RuntimeException failure) {
        nextSaveFailure.set(checkNotNull(failure));
    }

    @Override
    public void saveValue(String key, Object value) {
        replaceValues(valuesByKey -> new MapWriter(valuesByKey).saveValue(key, value));
    }

    @Override
    public void saveValueEncrypted(String key, Object value) {
        replaceValues(valuesByKey -> new MapWriter(valuesByKey).saveValueEncrypted(key, value));
    }

    @Override
    public void clearValue(String key) {
        replaceValues(valuesByKey -> new MapWriter(valuesByKey).clearValue(key));
    }

    @Override
    public void update(Consumer<? super VarStoreTransaction> updater) {
        replaceValues(valuesByKey -> VarStoreChanges.collect(updater, this).applyTo(new MapWriter(valuesByKey)));
    }

    @Override
    public void clearAll() {
        replaceValues(Map::clear);
    }

    @Override
    public void clearAllWithPrefix(String keyPrefix) {
        replaceValues(valuesByKey -> valuesByKey.keySet().removeIf(key -> key.startsWith(keyPrefix)));
    }

    /// Applies `updater` to a copy of the stored values, then replaces the stored values with the copy. If `updater` throws, no stored value changes.
    private void replaceValues(Consumer<Map<String, String>> updater) {
        synchronized (lock) {
            var updatedValuesByKey = new HashMap<>(serialisedValuesByKey);
            updater.accept(updatedValuesByKey);
            serialisedValuesByKey.clear();
            serialisedValuesByKey.putAll(updatedValuesByKey);
        }
    }

    @Override
    public List<ExportedEntry> exportEntries() {
        return exportEntriesWithPrefix("");
    }

    @Override
    public List<ExportedEntry> exportEntriesWithPrefix(String keyPrefix) {
        var entries = new ArrayList<ExportedEntry>();
        snapshot().forEach((key, stored) -> {
            if (key.startsWith(keyPrefix)) {
                String scopedKey = key.substring(keyPrefix.length());
                entries.add(EnvelopeEncryption.isEnvelope(stored)
                            ? new ExportedEntry(scopedKey, true, null)
                            : new ExportedEntry(scopedKey, false, stored));
            }
        });
        return entries;
    }

    @Override
    public Set<String> keysStartingWith(String prefix) {
        return keysWithPrefix("", prefix);
    }

    @Override
    public Set<String> keysWithPrefix(String keyPrefix, String prefix) {
        String fullPrefix = keyPrefix + prefix;
        var keys = new HashSet<String>();
        snapshot().keySet().forEach(key -> {
            if (key.startsWith(fullPrefix)) {
                keys.add(key.substring(keyPrefix.length()));
            }
        });
        return keys;
    }

    /// @return a copy of the current stored values
    private Map<String, String> snapshot() {
        synchronized (lock) {
            return new HashMap<>(serialisedValuesByKey);
        }
    }

    @Override
    public <T> Optional<T> readValue(TypeToken<T> type, String key) {
        JavaType javaType = mapper.constructType(type.getType());
        return rawStoredValue(key).map(encodedValue -> getAsUnchecked(() -> mapper.readerFor(javaType).readValue(encodedValue)));
    }

    @Override
    public <T> Optional<T> readValueEncrypted(TypeToken<T> type, String key) {
        JavaType javaType = mapper.constructType(type.getType());
        String stored = rawStoredValue(key).orElse(null);
        if (stored == null) {
            return Optional.empty();
        }
        checkState(EnvelopeEncryption.isEnvelope(stored),
                   "value under '%s' read via readValueEncrypted is not an encryption envelope", key);
        String plaintext = stored.substring(EnvelopeEncryption.ENVELOPE_PREFIX.length());
        try {
            return Optional.of(mapper.readerFor(javaType).readValue(plaintext));
        } catch (JsonProcessingException e) {
            throw UnreadableValueException.createUnparseable("", key, type, e);
        }
    }

    @Override
    public VarStore forUser(String userId) {
        Utils.validateUserId(userId);
        return new UserScopedVarStore(this, userId + '.');
    }

    public Set<String> allKeys() {
        synchronized (lock) {
            return ImmutableSet.copyOf(serialisedValuesByKey.keySet());
        }
    }

    public Optional<String> rawStoredValue(String key) {
        synchronized (lock) {
            return Optional.ofNullable(serialisedValuesByKey.get(key));
        }
    }

    private final class MapWriter implements VarStoreWriter {
        private final Map<String, String> valuesByKey;

        MapWriter(Map<String, String> valuesByKey) {
            this.valuesByKey = checkNotNull(valuesByKey);
        }

        @Override
        public void saveValue(String key, Object value) {
            save(key, "", value);
        }

        @Override
        public void saveValueEncrypted(String key, Object value) {
            save(key, EnvelopeEncryption.ENVELOPE_PREFIX, value);
        }

        private void save(String key, String storedFormPrefix, Object value) {
            throwIfPresent(nextSaveFailure);
            valuesByKey.put(key, storedFormPrefix + getAsUnchecked(() -> mapper.writeValueAsString(value)));
        }

        @Override
        public void clearValue(String key) {
            throwIfPresent(nextClearFailure);
            valuesByKey.remove(key);
        }

        /// Clears `nextFailure`, and throws the failure that `nextFailure` held, if any.
        private static void throwIfPresent(AtomicReference<@Nullable RuntimeException> nextFailure) {
            RuntimeException failure = nextFailure.getAndSet(null);
            if (failure != null) {
                throw failure;
            }
        }
    }
}
