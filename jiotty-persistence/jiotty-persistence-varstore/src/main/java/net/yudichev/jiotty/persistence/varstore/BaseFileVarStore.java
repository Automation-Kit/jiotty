package net.yudichev.jiotty.persistence.varstore;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.google.common.collect.ImmutableSet;
import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.security.EnvelopeEncryption;
import net.yudichev.jiotty.common.security.UndecryptableEnvelopeException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.nio.file.Files.createDirectories;
import static java.nio.file.Files.createFile;
import static java.nio.file.Files.isRegularFile;
import static java.nio.file.Files.move;
import static java.nio.file.Files.readAllBytes;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static net.yudichev.jiotty.common.lang.Locks.inLock;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

abstract class BaseFileVarStore implements PrefixClearableVarStore {
    private static final ObjectMapper OBJECT_MAPPER = VarStoreJson.INDENTED;

    protected final Logger logger = LogManager.getLogger(getClass());

    private final Path storeFile;
    private final Path storeFileTmp;
    private final Lock lock = new ReentrantLock();
    private final @Nullable EnvelopeEncryption encryption;

    BaseFileVarStore(Path storeFile, @Nullable EnvelopeEncryption encryption) {
        this.storeFile = checkNotNull(storeFile, "storeFile");
        logger.info("Using store file {}", this.storeFile.toAbsolutePath());
        storeFileTmp = this.storeFile.resolveSibling("data.tmp");
        this.encryption = encryption;
    }

    @Override
    public void saveValue(String key, Object value) {
        updateConfig(configNode -> new ConfigNodeWriter(configNode).saveValue(key, value));
    }

    @Override
    public void saveValueEncrypted(String key, Object value) {
        updateConfig(configNode -> new ConfigNodeWriter(configNode).saveValueEncrypted(key, value));
    }

    @Override
    public void clearValue(String key) {
        updateConfig(configNode -> new ConfigNodeWriter(configNode).clearValue(key));
    }

    @Override
    public void update(Consumer<? super VarStoreTransaction> updater) {
        updateConfig(configNode -> VarStoreChanges.collect(updater, this).applyTo(new ConfigNodeWriter(configNode)));
    }

    @Override
    public void clearAll() {
        updateConfig(ObjectNode::removeAll);
    }

    @Override
    public void clearAllWithPrefix(String keyPrefix) {
        updateConfig(configNode -> {
            var toRemove = new ArrayList<String>();
            configNode.fieldNames().forEachRemaining(name -> {
                if (name.startsWith(keyPrefix)) {
                    toRemove.add(name);
                }
            });
            configNode.remove(toRemove);
        });
    }

    @Override
    public List<ExportedEntry> exportEntries() {
        return exportEntriesWithPrefix("");
    }

    @Override
    public List<ExportedEntry> exportEntriesWithPrefix(String keyPrefix) {
        return inLock(lock, () -> getAsUnchecked(() -> {
            ObjectNode configNode = readConfig();
            var entries = new ArrayList<ExportedEntry>();
            configNode.fieldNames().forEachRemaining(name -> {
                if (name.startsWith(keyPrefix)) {
                    JsonNode value = configNode.get(name);
                    // A value stored encrypted at rest is a secret — report it redacted, without decrypting; everything else exports as its stored JSON.
                    entries.add(value.isTextual() && EnvelopeEncryption.isEnvelope(value.textValue())
                                ? new ExportedEntry(name.substring(keyPrefix.length()), true, null)
                                : new ExportedEntry(name.substring(keyPrefix.length()), false, value.toString()));
                }
            });
            return entries;
        }));
    }

    @Override
    public Set<String> keysStartingWith(String prefix) {
        return keysWithPrefix("", prefix);
    }

    @Override
    public Set<String> keysWithPrefix(String keyPrefix, String prefix) {
        String fullPrefix = keyPrefix + prefix;
        return inLock(lock, () -> getAsUnchecked(() -> {
            var keys = ImmutableSet.<String>builder();
            readConfig().fieldNames().forEachRemaining(name -> {
                if (name.startsWith(fullPrefix)) {
                    keys.add(name.substring(keyPrefix.length()));
                }
            });
            return keys.build();
        }));
    }

    @Override
    public <T> Optional<T> readValue(TypeToken<T> type, String key) {
        return inLock(lock, () -> getAsUnchecked(() -> {
            ObjectNode configNode = readConfig();

            JavaType javaType = OBJECT_MAPPER.constructType(type.getType());
            return Optional.ofNullable(configNode.get(key))
                           .map(valueNode -> getAsUnchecked(() -> OBJECT_MAPPER.readerFor(javaType).readValue(valueNode)));
        }));
    }

    @Override
    public <T> Optional<T> readValueEncrypted(TypeToken<T> type, String key) {
        EnvelopeEncryption enc = requireEncryption();
        JsonNode valueNode = inLock(lock, () -> getAsUnchecked(() -> readConfig().get(key)));
        if (valueNode == null) {
            return Optional.empty();
        }
        checkState(valueNode.isTextual() && EnvelopeEncryption.isEnvelope(valueNode.textValue()),
                   "value under '%s' read via readValueEncrypted is not an encryption envelope", key);
        String plaintextJson;
        try {
            plaintextJson = enc.decrypt(VarStoreAad.of("", key), valueNode.textValue());
        } catch (UndecryptableEnvelopeException e) {
            throw UnreadableValueException.createUndecryptable("", key, e);
        }
        JavaType javaType = OBJECT_MAPPER.constructType(type.getType());
        try {
            return Optional.of(OBJECT_MAPPER.readerFor(javaType).readValue(plaintextJson));
        } catch (JsonProcessingException e) {
            throw UnreadableValueException.createUnparseable("", key, type, e);
        }
    }

    private EnvelopeEncryption requireEncryption() {
        checkState(encryption != null, "VarStore not configured with encryption");
        return encryption;
    }

    private void updateConfig(Consumer<ObjectNode> updater) {
        inLock(lock, () -> {
            ObjectNode configNode = getAsUnchecked(this::readConfig);
            updater.accept(configNode);
            asUnchecked(() -> writeConfigLocked(configNode));
        });
    }

    private void writeConfigLocked(ObjectNode configNode) throws IOException {
        OBJECT_MAPPER.writeValue(storeFileTmp.toFile(), configNode);
        move(storeFileTmp, storeFile, REPLACE_EXISTING);
    }

    private ObjectNode readConfig() throws IOException {
        if (!isRegularFile(storeFile)) {
            createDirectories(storeFile.getParent());
            createFile(storeFile);
        }

        ObjectNode configNode;
        byte[] contents = readAllBytes(storeFile);
        if (contents.length > 0) {
            configNode = OBJECT_MAPPER.readValue(contents, ObjectNode.class);
        } else {
            configNode = OBJECT_MAPPER.createObjectNode();
        }

        return configNode;
    }

    /// A [VarStoreWriter] that makes each change on an [ObjectNode] holding the contents of the store file, and leaves the file itself unchanged.
    private final class ConfigNodeWriter implements VarStoreWriter {
        private final ObjectNode configNode;

        public ConfigNodeWriter(ObjectNode configNode) {
            this.configNode = checkNotNull(configNode);
        }

        @Override
        public void saveValue(String key, Object value) {
            configNode.set(key, OBJECT_MAPPER.valueToTree(value));
        }

        @Override
        public void saveValueEncrypted(String key, Object value) {
            EnvelopeEncryption enc = requireEncryption();
            String plaintextJson = getAsUnchecked(() -> OBJECT_MAPPER.writeValueAsString(value));
            configNode.set(key, TextNode.valueOf(enc.encrypt(VarStoreAad.of("", key), plaintextJson)));
        }

        @Override
        public void clearValue(String key) {
            configNode.remove(key);
        }
    }
}
