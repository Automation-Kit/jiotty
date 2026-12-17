package net.yudichev.jiotty.user.ui;

import net.yudichev.jiotty.common.lang.Closeable;

import java.util.function.Consumer;

/// The number of displayables streams that the user's clients hold open.
public interface OpenStreamCount {
    /// Subscribes `consumer` to the number of open displayables streams. `consumer` receives the current number first, then each new number, one delivery at
    /// a time.
    ///
    /// @return a handle whose closure ends the deliveries to `consumer`
    /// @throws IllegalStateException if the number is not available yet
    Closeable subscribe(Consumer<Integer> consumer);
}
