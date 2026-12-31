package net.yudichev.jiotty.persistence.varstore;

import net.yudichev.jiotty.common.lang.MutableReference;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.CompletableFuture.runAsync;
import static org.assertj.core.api.Assertions.assertThat;

/// Assertions on [VarStore#update] that hold for every [VarStore].
final class VarStoreUpdateAssertions {
    private VarStoreUpdateAssertions() {
    }

    /// Asserts that a save on another thread waits for an [VarStore#update] that has read the value, and that the saved value is stored in the end.
    ///
    /// @param store must have encryption configured
    static void assertAConcurrentSaveWaitsForTheUpdate(VarStore store) {
        store.saveValueEncrypted("token", "old");
        var concurrentSave = new MutableReference<CompletableFuture<Void>>();

        store.update(transaction -> {
            assertThat(transaction.readValueEncrypted(String.class, "token")).hasValue("old");
            concurrentSave.set(runAsync(() -> store.saveValueEncrypted("token", "new")));
            assertThat(concurrentSave.get()).failsWithin(Duration.ofMillis(200)).withThrowableThat().isInstanceOf(TimeoutException.class);
            transaction.clearValue("token");
        });

        assertThat(concurrentSave.get()).succeedsWithin(Duration.ofSeconds(10));
        assertThat(store.readValueEncrypted(String.class, "token")).hasValue("new");
    }
}
