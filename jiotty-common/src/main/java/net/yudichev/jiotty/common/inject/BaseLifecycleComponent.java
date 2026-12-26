package net.yudichev.jiotty.common.inject;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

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
    private static final Logger logger = LogManager.getLogger(BaseLifecycleComponent.class);

    private final Lock lifecycleStateLock = new ReentrantLock();
    /// True from the moment [#start()] begins until [#stop()] begins. [#ifNotStopped(Runnable)] reads the flag from producer callback threads with an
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

    /// Passes `operation` to `submitter`, which submits `operation` to an executor or a queue, if this component is started.
    ///
    /// A call that another thread makes during [#start()] waits for the start to finish.
    ///
    /// [#doStop()] can run on another thread while `operation` is running. If `operation` uses state that is unsafe to use while [#doStop()] is running,
    /// `operation` must use that state inside [#whenNotLifecycling(Supplier)], whose argument never runs at the same time as [#doStart()] or [#doStop()].
    ///
    /// @param <T> the type of the operation's value
    /// @return the operation's outcome. The future never completes in any of these cases:
    /// - this component is not started when this method is called;
    /// - this component stops before the operation starts, even when the operation was submitted before the stop;
    /// - the submission or the operation fails once this component has stopped.
    protected final <T> CompletableFuture<T> submitWhileStarted(Function<Supplier<CompletableFuture<T>>, CompletableFuture<T>> submitter,
                                                                Supplier<? extends CompletableFuture<T>> operation) {
        // The submitted operation re-checks isStarted() when it starts, which can be after this component has stopped.
        return executeWhileStarted(() -> submitter.apply(() -> isStarted() ? operation.get() : new CompletableFuture<>()));
    }

    /// Runs `operation` on the calling thread if this component is started.
    ///
    /// A call that another thread makes during [#start()] waits for the start to finish.
    ///
    /// [#doStop()] can run on another thread while `operation` is running. If `operation` uses state that is unsafe to use while [#doStop()] is running,
    /// `operation` must use that state inside [#whenNotLifecycling(Supplier)], whose argument never runs at the same time as [#doStart()] or [#doStop()].
    ///
    /// @param <T> the type of the operation's value
    /// @return the operation's outcome. The future never completes if this component is not started, or if the operation fails once this component has
    ///         stopped.
    protected final <T> CompletableFuture<T> executeWhileStarted(Supplier<? extends CompletableFuture<T>> operation) {
        if (!isStartedAfterWaitingForStart()) {
            return new CompletableFuture<>();
        }
        CompletableFuture<T> outcome;
        try {
            outcome = operation.get();
        } catch (RuntimeException e) {
            if (isStarted()) {
                throw e;
            }
            return logFailureAndCreateNeverCompletingFuture(e);
        }
        return outcome.exceptionallyCompose(e -> isStarted() ? CompletableFuture.failedFuture(e) : logFailureAndCreateNeverCompletingFuture(e));
    }

    /// Checks whether this component is started. If another thread is running [#start()], this method first waits for [#start()] to finish.
    ///
    /// If [#stop()] is running, this method returns `false` immediately. Waiting for [#stop()] could deadlock, because [#doStop()] can be waiting for the
    /// calling thread to finish.
    ///
    /// @return `true` if this component is started
    private boolean isStartedAfterWaitingForStart() {
        if (isStarted()) {
            return true;
        }
        // While start() runs, startAttempted is true and started is false. While stop() runs, both are false.
        // Opaque: stop() clears startAttempted before its volatile write to started. If isStarted() read the value that stop() wrote, this read therefore
        // returns false.
        boolean startMayBeRunning = startAttempted.getOpaque();
        // start() holds the lifecycle lock until it finishes, so acquiring the lock waits for start().
        return startMayBeRunning && whenNotLifecycling(this::isStartedPlain);
    }

    private <T> CompletableFuture<T> logFailureAndCreateNeverCompletingFuture(Throwable failure) {
        logger.debug("{}: ignoring the failure of an operation, because this component has stopped", this, failure);
        return new CompletableFuture<>();
    }

    protected void doStart() {
    }

    protected void doStop() {
    }
}
