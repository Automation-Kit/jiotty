package net.yudichev.jiotty.common.inject;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.Locks.inLock;

@SuppressWarnings("AbstractClassWithoutAbstractMethods") // designed for extension
public abstract class BaseLifecycleComponent implements LifecycleComponent {
    private final Lock lifecycleStateLock = new ReentrantLock();
    /// True from the moment [#start()] begins until [#stop()] finishes. [#ifNotStopped(Runnable)] reads the flag from producer callback threads with an
    /// opaque read and no lock, which keeps the callback path cheap. The lifecycle lock orders the accesses of the lifecycle transitions below, so those
    /// accesses need no stronger mode.
    private final AtomicBoolean startAttempted = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();

    @Override
    public final void start() {
        inLock(lifecycleStateLock, () -> {
            checkState(!startAttempted.getPlain(), "Component %s is already started", this);
            startAttempted.setOpaque(true);
            doStart();
            started.set(true);
        });
    }

    @Override
    public final void stop() {
        inLock(lifecycleStateLock, () -> {
            if (startAttempted.getPlain()) {
                startAttempted.setOpaque(false);
                started.set(false);
                doStop();
            }
        });
    }

    protected final boolean isStarted() {
        return started.get();
    }

    protected final boolean isStartedOpaque() {
        return started.getOpaque();
    }

    protected final boolean isStartedPlain() {
        return started.getPlain();
    }

    protected final void checkStarted() {
        checkState(isStarted(), "Component %s is not started or already stopped", this);
    }

    protected final void whenNotLifecycling(Runnable action) {
        inLock(lifecycleStateLock, action);
    }

    protected final void whenStartedAndNotLifecycling(Runnable action) {
        whenNotLifecycling(() -> {
            checkStarted();
            action.run();
        });
    }

    /// Runs `action` unless this component has stopped. This method guards a callback from a producer to which this component subscribed. The producer keeps
    /// firing until the unsubscribe takes effect, which can be after this component stopped. [#whenStartedAndNotLifecycling(Runnable)] throws in that case,
    /// but this method returns quietly, because a producer cannot tell an exception caused by the stop apart from one caused by a fault.
    ///
    /// The admitted window opens at [#doStart()], so a value that a producer delivers synchronously on subscription reaches the component.
    ///
    /// **Call this method inside the submitted task, not around the submission.** The check is exact when it runs on the component's own executor, at the
    /// cost of one opaque read and no lock. [#stop()] clears the flag before running [#doStop()], and the executor outlives that call. A task that reads
    /// `true` is therefore running ahead of all teardown, and teardown still releases anything that the task acquires. A check on the producer's thread
    /// races with [#stop()] and can let `action` run after teardown.
    ///
    /// The submission itself must use a form that discards the task once the executor is closed. A producer whose unsubscribe has yet to take effect then
    /// never receives a rejection on the producer's own thread.
    protected final void ifNotStopped(Runnable action) {
        if (startAttempted.getOpaque()) {
            action.run();
        }
    }

    protected final <T> T whenNotLifecycling(Supplier<T> supplier) {
        return inLock(lifecycleStateLock, supplier);
    }

    protected final <T> T whenStartedAndNotLifecycling(Supplier<T> supplier) {
        return whenNotLifecycling(() -> {
            checkStarted();
            return supplier.get();
        });
    }

    /// Hands `operation` to `submitter`, which runs it later, while this component is started.
    ///
    /// @param <T> the type of the operation's value
    /// @return the operation's outcome, or a future that never completes if this component stops before the operation starts, even when the operation was
    ///         submitted before the stop
    protected final <T> CompletableFuture<T> submitWhileStarted(Function<Supplier<CompletableFuture<T>>, CompletableFuture<T>> submitter,
                                                                Supplier<? extends CompletableFuture<T>> operation) {
        // The submitted operation re-checks isStarted() when it starts, which can be after this component has stopped.
        return whenNotLifecycling(() -> isStartedPlain()
                                        ? submitter.apply(() -> isStarted() ? operation.get() : new CompletableFuture<>())
                                        : new CompletableFuture<>());
    }

    protected void doStart() {
    }

    protected void doStop() {
    }
}
