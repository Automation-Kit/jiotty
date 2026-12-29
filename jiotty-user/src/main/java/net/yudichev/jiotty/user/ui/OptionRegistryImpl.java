package net.yudichev.jiotty.user.ui;

import com.google.common.collect.ImmutableList;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.observer.Listeners;
import net.yudichev.jiotty.user.ui.options.Option;
import net.yudichev.jiotty.user.ui.options.OptionPersistence;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.forCloseables;
import static net.yudichev.jiotty.common.lang.Closeable.idempotent;
import static net.yudichev.jiotty.user.ui.UIServerModule.Dependency;

public final class OptionRegistryImpl extends BaseLifecycleComponent implements OptionRegistry {
    private static final Logger logger = LogManager.getLogger(OptionRegistryImpl.class);

    private final Map<String, Option<?>> optionsByKey = new LinkedHashMap<>();
    private final List<Closeable> optionsPersistenceRegistrations = new ArrayList<>();
    private final Listeners<Void> snapshotChangeListeners = new Listeners<>();
    private final OptionPersistence persistence;
    private final OptionValueListener valueListener;

    @Inject
    public OptionRegistryImpl(OptionPersistence persistence, @Dependency OptionValueListener valueListener) {
        this.persistence = checkNotNull(persistence, "persistence");
        this.valueListener = checkNotNull(valueListener, "valueListener");
    }

    @Override
    public Closeable register(Option<?> option) {
        checkNotNull(option, "option");
        return whenStartedAndNotLifecycling(() -> {
            checkArgument(!optionsByKey.containsKey(option.meta().key()), "Option for key %s already registered: %s", option.meta().key(), option);
            persistence.load(option);
            optionsByKey.put(option.meta().key(), option);
            Closeable persistenceRegistration = addPersistingListener(option);
            optionsPersistenceRegistrations.add(persistenceRegistration);
            logger.info("Registered option {}", option.meta().key());
            snapshotChangeListeners.notify(null);
            // An owner commonly unregisters from its own teardown, which can run after this registry has stopped, so this takes the lifecycle lock and does
            // nothing once stopped. Notifying the snapshot listeners then reaches subscribers whose executor has already terminated, and this registry's own
            // state is unreachable by that point.
            return idempotent(() -> whenNotLifecycling(() -> {
                if (isStartedPlain() && optionsByKey.remove(option.meta().key(), option)) {
                    Closeable.closeIfNotNull(persistenceRegistration);
                    optionsPersistenceRegistrations.remove(persistenceRegistration);
                    logger.info("Unregistered option {}", option.meta().key());
                    snapshotChangeListeners.notify(null);
                }
            }));
        });
    }

    @Override
    public Optional<Option<?>> find(String key) {
        return whenStartedAndNotLifecycling(() -> Optional.ofNullable(optionsByKey.get(key)));
    }

    @Override
    public Collection<Option<?>> all() {
        return whenStartedAndNotLifecycling(() -> ImmutableList.copyOf(optionsByKey.values()));
    }

    @Override
    public Closeable subscribeToSnapshotChanges(Runnable onChanged) {
        checkNotNull(onChanged, "onChanged");
        return whenStartedAndNotLifecycling(() -> {
            Closeable subscription = snapshotChangeListeners.addListener(_ -> onChanged.run());
            onChanged.run();
            return subscription;
        });
    }

    @Override
    protected void doStop() {
        Closeable.closeSafelyIfNotNull(logger, forCloseables(optionsPersistenceRegistrations));
    }

    private <T> Closeable addPersistingListener(Option<T> option) {
        return option.addChangeListener(new PersistingChangeListener<>(option.value()));
    }

    /// A change listener of one registered option. Each delivery does the following, in order:
    ///
    /// - saves the option if the option's value differs from the value last loaded or saved;
    /// - invokes the [OptionValueListener];
    /// - notifies [#snapshotChangeListeners].
    ///
    /// The first delivery comes when the listener is added.
    ///
    /// @param <T> the type of the option's value
    private final class PersistingChangeListener<T> implements Consumer<Option<T>> {
        /// The option's value as last loaded or saved, `null` where the option held none.
        private @Nullable T persistedValue;

        /// @param loadedValue the option's value after loading, `null` where the option holds no value
        PersistingChangeListener(@Nullable T loadedValue) {
            persistedValue = loadedValue;
        }

        @Override
        public void accept(Option<T> option) {
            T value = option.value();
            if (!Objects.equals(value, persistedValue)) {
                persistence.save(option);
                persistedValue = value;
            }
            try {
                valueListener.onValue(option);
            } catch (RuntimeException e) {
                logger.info("The value listener failed on option {}", option.meta().key(), e);
            }
            snapshotChangeListeners.notify(null);
        }
    }
}
