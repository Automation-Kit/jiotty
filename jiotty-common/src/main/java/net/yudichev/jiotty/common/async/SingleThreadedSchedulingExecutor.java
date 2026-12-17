package net.yudichev.jiotty.common.async;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.BaseIdempotentCloseable;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.Runnables;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/// A single-threaded [SchedulingExecutor] backed by a one-thread [ScheduledThreadPoolExecutor]. The queue of pending immediate tasks, from
/// [#execute(Runnable)] and [#submit(Callable)], is bounded, so a blocked thread cannot push the shared JVM towards OOM. A submit beyond `maxQueueSize` is
/// rejected with [RejectedExecutionException]. Scheduled and periodic tasks (`schedule*`) do not count against the bound.
///
/// An executor constructed while an [ExecutorOwner] is [current][ExecutorOwner#CURRENT] reports a full queue to that owner before throwing the
/// [QueueFullException]. The executor also lets the owner discard the executor's backlog. The immediate tasks queued until then are skipped, and the
/// future of a skipped [#submit(Callable)] never completes.
///
/// When a [MeterRegistry] is supplied, the executor publishes these meters, tagged `name`/`family`, and removes the meters when the executor closes:
/// - the standard [ExecutorServiceMetrics] meters for queue depth, active and pool threads, execution and queue-wait times, and completed tasks;
/// - a custom `executor.queued.immediate` gauge of the immediate tasks waiting to run, which grows while a task blocks the thread;
/// - a custom `executor.rejected` counter of the submits rejected because the queue was full.
///
/// Prometheus shows Micrometer's dot-separated names with underscores: `executor.queued.immediate` becomes `executor_queued_immediate`.
///
/// [#close()] keeps the pool live while it runs the immediate-task backlog to completion, including any immediate follow-ups that those tasks submit.
/// [#close()] then shuts the pool down and cancels every scheduled or periodic task that has yet to fire. A task that schedules a new run during the drain
/// runs on the live pool. A throttle that re-arms a timer is such a task. A fixed deadline bounds a backlog that keeps feeding itself.
public final class SingleThreadedSchedulingExecutor extends BaseIdempotentCloseable implements SchedulingExecutor, StringFormattable {
    private static final Logger logger = LogManager.getLogger(SingleThreadedSchedulingExecutor.class);
    /// Bounds both the immediate-backlog drain and the pool termination in [#close()], so a wedged task cannot hold shutdown open indefinitely.
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);

    private final Set<Closeable> scheduleHandles = Sets.newConcurrentHashSet();
    /// Pending immediate — `execute`/`submit`, not scheduled — tasks not yet started; the value the bound is enforced against. Scheduled/periodic tasks share
    /// the underlying JDK queue but are deliberately excluded, so a handful of long-lived periodic schedules never eat into the immediate-task headroom.
    private final AtomicInteger pendingImmediateTasks = new AtomicInteger();
    private final @Nullable ExecutorOwner owner;
    /// The submission view: the metering wrapper when a registry is supplied, otherwise [#delegatePool] itself.
    private final ScheduledExecutorService executor;
    /// The concrete pool. [#close()] submits the drain barrier and terminates the pool through it.
    private final ScheduledThreadPoolExecutor delegatePool;
    private final int maxQueueSize;
    private final String threadNameBase;
    private final BiConsumer<String, Throwable> taskExceptionHandler;
    @Nullable
    private final Counter rejectedCounter;
    private final Runnable meterCleanup;
    private final Duration shutdownTimeout;
    /// Advanced by each [#discardBacklog()]; a task queued under an earlier generation is skipped. Plain rather than volatile, so that queuing and running a
    /// task cost no access beyond the counter's own: the counter's read-modify-writes order every read of this field after the discard it must observe.
    private int backlogGeneration;

    public SingleThreadedSchedulingExecutor(String threadNameBase) {
        this(threadNameBase, threadNameBase, ExecutorFactory.DEFAULT_MAX_QUEUE_SIZE, new ListenerBackedTaskExceptionHandlerRegistry(), null);
    }

    /// Matches [ExecutorFactory#createSingleThreadedSchedulingExecutor(String, String, int)] so a `SingleThreadedSchedulingExecutor::new` reference is itself
    /// an unmetered [ExecutorFactory]; each executor gets its own exception-handler registry.
    public SingleThreadedSchedulingExecutor(String name, String family, int maxQueueSize) {
        this(name, family, maxQueueSize, new ListenerBackedTaskExceptionHandlerRegistry(), null);
    }

    SingleThreadedSchedulingExecutor(String name,
                                     String family,
                                     int maxQueueSize,
                                     ListenerBackedTaskExceptionHandlerRegistry exceptionHandler,
                                     @Nullable MeterRegistry meterRegistry) {
        this(name, family, maxQueueSize, exceptionHandler, meterRegistry, SHUTDOWN_TIMEOUT);
    }

    @VisibleForTesting
    SingleThreadedSchedulingExecutor(String name,
                                     String family,
                                     int maxQueueSize,
                                     ListenerBackedTaskExceptionHandlerRegistry exceptionHandler,
                                     @Nullable MeterRegistry meterRegistry,
                                     Duration shutdownTimeout) {
        this(name, family, maxQueueSize, exceptionHandler, meterRegistry, shutdownTimeout, new ScheduledThreadPoolExecutor(1, new ThreadFactoryBuilder()
                .setNameFormat(name + "-%s")
                .setDaemon(true)
                .build()));
    }

    /// @param delegatePool a one-thread pool, which this executor configures and owns
    @VisibleForTesting
    SingleThreadedSchedulingExecutor(String name,
                                     String family,
                                     int maxQueueSize,
                                     ListenerBackedTaskExceptionHandlerRegistry exceptionHandler,
                                     @Nullable MeterRegistry meterRegistry,
                                     Duration shutdownTimeout,
                                     ScheduledThreadPoolExecutor delegatePool) {
        checkArgument(maxQueueSize > 0, "maxQueueSize must be positive: %s", maxQueueSize);
        threadNameBase = checkNotNull(name, "name");
        checkNotNull(family, "family");
        this.maxQueueSize = maxQueueSize;
        this.shutdownTimeout = checkNotNull(shutdownTimeout, "shutdownTimeout");
        taskExceptionHandler = checkNotNull(exceptionHandler, "exceptionHandler")::onTaskException;
        this.delegatePool = checkNotNull(delegatePool, "delegatePool");
        // Evict a cancelled scheduled task from the queue at cancel time instead of holding it (and its captured graph) until its fire time — matters for
        // cancel-and-reschedule patterns like debounce. Set on the concrete pool because the ExecutorServiceMetrics wrapper does not expose these setters.
        delegatePool.setRemoveOnCancelPolicy(true);
        // Shutdown discards any pending delayed task, so awaitTermination completes once the immediate work is done.
        delegatePool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        if (meterRegistry == null) {
            executor = delegatePool;
            rejectedCounter = null;
            meterCleanup = () -> {};
        } else {
            var tags = Tags.of("family", family);
            // monitor(...) both wraps the executor to time each task (execution + queue-wait) and registers the queue/active/pool/completed gauges; it tags
            // every meter with name=<name> plus these tags. The unique per-instance name lets the same-family gauges coexist without collision.
            executor = ExecutorServiceMetrics.monitor(meterRegistry, delegatePool, name, tags);
            rejectedCounter = meterRegistry.counter("executor.rejected", Tags.of("name", name, "family", family, "reason", "queue_full"));
            // executor.queued (from monitor) is total queue depth; this gauge is the immediate-task (not scheduled) count the bound is enforced against.
            Gauge.builder("executor.queued.immediate", pendingImmediateTasks, AtomicInteger::get)
                 .tags("name", name, "family", family)
                 .register(meterRegistry);
            meterCleanup = () -> removeMeters(meterRegistry, name, family);
        }
        owner = ExecutorOwner.CURRENT.isBound() ? ExecutorOwner.CURRENT.get() : null;
        // Last, so the owner cannot discard the backlog of an executor still being constructed.
        if (owner != null) {
            owner.addBacklogDiscarder(this::discardBacklog);
        }
    }

    @Override
    public <T> CompletableFuture<T> submit(Callable<? extends T> task) {
        var resultFuture = new CompletableFuture<T>();
        reserveAndPost("task", () -> {
            try {
                resultFuture.complete(task.call());
            } catch (Exception e) {
                resultFuture.completeExceptionally(e);
            }
        });
        return resultFuture;
    }

    @Override
    public void execute(String taskName, Runnable command) {
        reserveAndPost(taskName, command);
    }

    @Override
    public boolean tryExecute(String taskName, Runnable command) {
        if (delegatePool.isShutdown()) {
            return false;
        }
        try {
            reserveAndPost(taskName, command);
            return true;
        } catch (RejectedExecutionException e) {
            // A shutdown that begins after the check above makes the pool reject the post, and still means `false`.
            if (delegatePool.isShutdown()) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public Closeable schedule(Duration delay, Runnable command) {
        // A delay longer than Long.MAX_VALUE nanoseconds (about 292 years) is scheduled at Long.MAX_VALUE nanoseconds.
        long delayNanos = NANOSECONDS.convert(delay);
        var handle = new ScheduledHandle();
        scheduleHandles.add(handle);
        try {
            // The fired task releases its own handle: once the schedule has run, no other code path removes it from scheduleHandles.
            handle.setFuture(executor.schedule(guard("scheduled task", () -> {
                scheduleHandles.remove(handle);
                command.run();
            }), delayNanos, NANOSECONDS));
        } catch (RuntimeException e) {
            scheduleHandles.remove(handle);
            throw e;
        }
        return handle;
    }

    @Override
    public Closeable scheduleAtFixedRate(Duration initialDelay, Duration period, Runnable command) {
        var handle = new ScheduledHandle();
        handle.setFuture(executor.scheduleAtFixedRate(guard("scheduled task", command),
                                                      NANOSECONDS.convert(initialDelay),
                                                      NANOSECONDS.convert(period),
                                                      NANOSECONDS));
        scheduleHandles.add(handle);
        return handle;
    }

    @Override
    public void doClose() {
        // The drain and the pool termination share one deadline, so the total time spent here is bounded by shutdownTimeout.
        long deadlineNanoTime = System.nanoTime() + shutdownTimeout.toNanos();
        Closeable.closeSafelyIfNotNull(logger, scheduleHandles);
        logger.info("Shutting down {}", threadNameBase);
        if (!quiesceImmediateBacklog(deadlineNanoTime)) {
            logger.warn("Executor '{}' did not drain within {}; {} immediate task(s) still pending, forcing shutdown",
                        threadNameBase, shutdownTimeout, pendingImmediateTasks.get());
        }
        if (MoreExecutors.shutdownAndAwaitTermination(delegatePool, Math.max(0, deadlineNanoTime - System.nanoTime()), NANOSECONDS)) {
            logger.info("Shut down {}", threadNameBase);
        } else {
            logger.warn("Was not able to gracefully stop executor '{}' within {}", threadNameBase, shutdownTimeout);
        }
        meterCleanup.run();
    }

    /// Runs the immediate-task backlog to completion on the pool's single thread while the pool is live. A task that submits more immediate work during
    /// teardown, or schedules a new run, therefore runs on the pool thread. Each iteration posts a probe that runs after the current backlog and reads the
    /// count of queued immediate tasks **on the pool thread**. No task is mid-flight there, so the count is exactly the number of tasks still queued. That
    /// number includes every follow-up that an already-run task enqueued. A non-zero count means more work arrived behind the probe, and the loop runs
    /// again; zero means the backlog is empty. Delayed tasks never count as immediate tasks, so a re-armed timer cannot hold the drain open.
    ///
    /// @param deadlineNanoTime the [System#nanoTime()] value past which the drain gives up on a self-feeding backlog
    /// @return `true` once the backlog is empty, `false` if the deadline passed first
    private boolean quiesceImmediateBacklog(long deadlineNanoTime) {
        while (true) {
            // The probe reads the count on the pool thread, where no task is mid-flight, so it sees the true queued backlog. Submitting it straight to the
            // concrete pool keeps it off the immediate-task bound and the metered timer.
            Future<Integer> remainingImmediateTasks = delegatePool.submit(pendingImmediateTasks::get);
            try {
                // A non-positive remaining budget throws TimeoutException at once, so the deadline is the loop's exit even across many drain rounds.
                if (remainingImmediateTasks.get(deadlineNanoTime - System.nanoTime(), NANOSECONDS) == 0) {
                    return true;
                }
            } catch (InterruptedException e) {
                // An interrupt on the shutdown thread means "stop now": abandon the drain and let the caller force termination.
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException e) {
                return false;
            }
        }
    }

    @Override
    public String toString() {
        return toString(64);
    }

    @Override
    public void formatTo(Appendable appendable) {
        Append.to(appendable, getClass().getSimpleName());
        Append.to(appendable, '-');
        Append.to(appendable, threadNameBase);
    }

    @VisibleForTesting
    int scheduledHandleCount() {
        return scheduleHandles.size();
    }

    /// Reserves a slot against the immediate-task (not scheduled) bound — rejecting loudly (so a wedged thread cannot silently grow the heap toward OOM) when
    /// full. Called before enqueue; the slot is released by [#runImmediate] when the task starts. Only immediate `execute`/`submit` tasks are counted;
    /// scheduled/periodic tasks share the underlying JDK queue but must not consume the bound.
    private void reserveImmediateSlot() {
        // Each submit costs one unconditional atomic increment, and the reject path backs the increment out. The count can briefly exceed maxQueueSize by
        // the number of racing producers. Acceptance stays hard-bounded: a producer proceeds only when its pre-increment value was below the bound, so at
        // most maxQueueSize tasks are ever accepted at once.
        if (pendingImmediateTasks.getAndIncrement() >= maxQueueSize) {
            pendingImmediateTasks.getAndDecrement();
            if (rejectedCounter != null) {
                rejectedCounter.increment();
            }
            // A closed executor panics nothing: what reaches it then is a producer outliving its consumer, not work the owner has fallen behind on.
            ExecutorOwner ownerToPanic = isClosed() ? null : owner;
            var rejection = new QueueFullException("Executor '" + threadNameBase + "' rejected a task: queue is full (" + maxQueueSize + ')');
            if (ownerToPanic != null) {
                try {
                    ownerToPanic.onQueueFull(threadNameBase, rejection);
                } catch (RuntimeException e) {
                    // Reported to the task exception handler, so the caller receives the rejection itself.
                    taskExceptionHandler.accept("panicking the owner of " + threadNameBase, e);
                }
            }
            throw rejection;
        }
    }

    /// Reserves a bound slot for `command` and posts it to the pool, releasing the slot again if the post fails so [#pendingImmediateTasks] tracks exactly
    /// what the pool holds. Reservation throws once the immediate-task bound is reached; the post throws once the pool has shut down.
    private void reserveAndPost(String taskName, Runnable command) {
        reserveImmediateSlot();
        // Read after the reservation's read-modify-write, so a task queued after a discard carries the discard's generation.
        int generation = backlogGeneration;
        try {
            executor.execute(() -> runImmediate(generation, taskName, command));
        } catch (RuntimeException e) {
            pendingImmediateTasks.decrementAndGet();
            throw e;
        }
    }

    /// Runs one reserved immediate task on the executor thread. Releases the task's bound slot, then runs `command` under the exception guard unless a
    /// discard has passed the task. [Runnables#runGuarded] applies the guard without allocating, so an immediate submit wraps `command` in a single object.
    private void runImmediate(int generation, String taskName, Runnable command) {
        pendingImmediateTasks.decrementAndGet();
        // Read after the slot's read-modify-write, so a task that starts after a discard sees that discard's generation.
        if (generation == backlogGeneration) {
            Runnables.runGuarded(taskName, command, taskExceptionHandler);
        }
    }

    /// Skips every immediate task queued so far; each still holds its slot until the executor's thread reaches it. The owner calls it, never concurrently,
    /// and a task queued while it runs may be skipped or run.
    private void discardBacklog() {
        backlogGeneration++;
        // Publishes the new generation: a task queued or started after this read-modify-write orders its own on the same counter after it.
        pendingImmediateTasks.getAndAdd(0);
    }

    private static void removeMeters(MeterRegistry meterRegistry, String name, String family) {
        meterRegistry.getMeters().stream()
                     .filter(meter -> name.equals(meter.getId().getTag("name")) && family.equals(meter.getId().getTag("family")))
                     .forEach(meterRegistry::remove);
    }

    private Runnable guard(String task, Runnable command) {
        return Runnables.guarded(task, command, taskExceptionHandler);
    }

    /// A scheduled task's handle. Its future is set once the pool has taken the task, which a zero-delay task can outrun, so closing before then still cancels.
    private final class ScheduledHandle extends BaseIdempotentCloseable {
        /// `null` until the pool hands the future back; a close before then leaves the cancel to [#setFuture]. Written by the thread that schedules the task
        /// and read by the thread that closes the handle, which can be the pool's thread running the fired task.
        private volatile @Nullable Future<?> scheduledFuture;

        @Override
        protected void doClose() {
            scheduleHandles.remove(this);
            Future<?> future = scheduledFuture;
            if (future != null) {
                future.cancel(false);
            }
        }

        public void setFuture(Future<?> future) {
            scheduledFuture = future;
            if (isClosed()) {
                future.cancel(false);
            }
        }

        @Override
        public String toString() {
            return String.valueOf(scheduledFuture);
        }
    }
}
