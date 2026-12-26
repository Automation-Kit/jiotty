package net.yudichev.jiotty.connector.expopush;

import java.util.concurrent.CompletableFuture;

/// A listener to the events of [ExpoPushSender] that the [CompletableFuture] returned by the sender does not report. These events are:
/// - a push token found to be dead when the sender processes tickets or polls receipts;
/// - an unexpected technical failure while the sender processes tickets or polls receipts.
///
/// The sender calls every method on the sender's own single-threaded executor, one call at a time.
///
/// @implSpec An implementation must not block and must not throw.
public interface ExpoPushEventListener {
    ExpoPushEventListener NOOP = new ExpoPushEventListener() {
        @Override
        public void onDeadToken(String expoPushToken) {
        }

        @Override
        public void onUnexpectedError(String description) {
        }
    };

    /// Expo reported that this push token is no longer registered with APNs/FCM and must be removed from the server's device store.
    void onDeadToken(String expoPushToken);

    /// An unexpected condition that the caller should surface (e.g. admin alert): a ticket or receipt error other than `DeviceNotRegistered`, an unexpected
    /// response shape, or an HTTP failure during receipt polling. The description is already redacted — safe to log or include in alert bodies.
    void onUnexpectedError(String description);
}
