package net.yudichev.jiotty.common.app;

/// What an [Application] does when it panics, once it has discarded the tasks its executors had queued. Called once per start.
public interface PanicHandler {
    /// @param reason why, naming the executor whose queue filled up
    /// @implSpec runs on whichever thread panicked the application, which can be a producer's thread or a thread that holds a lock. An implementation
    ///           therefore must not block, and must not call [Application#start()], [Application#stop()] or [Application#close()]. A stop of the
    ///           panicking application deadlocks when it runs on a thread that holds a lock of one of the application's components, because that
    ///           component's stop waits for the same lock
    void onPanic(String reason, Throwable cause);
}
