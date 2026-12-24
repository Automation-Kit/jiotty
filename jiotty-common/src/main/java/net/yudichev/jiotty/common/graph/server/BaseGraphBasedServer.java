package net.yudichev.jiotty.common.graph.server;

import com.google.common.annotations.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.graph.Graph;
import net.yudichev.jiotty.common.graph.GraphMetrics;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.EvenMoreObjects;
import net.yudichev.jiotty.common.lang.backoff.BackOff;
import net.yudichev.jiotty.common.lang.backoff.ExponentialBackOff;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleSupplier;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.TimeUnit.DAYS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;

public abstract class BaseGraphBasedServer extends BaseLifecycleComponent {
    @VisibleForTesting
    static final Duration INITIAL_REINIT_DELAY = Duration.ofMillis(500);
    /// The interval to which the delay before re-initialising a panicked graph grows. Each delay is randomised by up to half of its interval either side.
    private static final Duration MAX_REINIT_INTERVAL = Duration.ofSeconds(30);
    /// How long a created graph must go without panicking before the re-init delay drops back to [#INITIAL_REINIT_DELAY]; a panic sooner, in a wave or
    /// outside one, takes the next, longer delay.
    @VisibleForTesting
    static final Duration HEALTHY_PERIOD_BEFORE_BACKOFF_RESET = Duration.ofMinutes(1);
    /// How long a graph may keep panicking, with no [#HEALTHY_PERIOD_BEFORE_BACKOFF_RESET] in between, before re-initialising stops; roughly the time an
    /// administrator is guaranteed to have reacted to the panic alerts.
    @VisibleForTesting
    static final long MAX_PANICKING_PERIOD_MILLIS = DAYS.toMillis(3);
    private static final int PANIC_COUNT_BEFORE_ALERT = 10;

    protected final CurrentDateTimeProvider timeProvider;
    private final Logger logger = LogManager.getLogger(getClass());
    private final Provider<SchedulingExecutor> executorProvider;
    private final List<ServerNode> nodes = new ArrayList<>();
    private final ExponentialBackOff reinitBackoff;
    private final GraphMetrics graphMetrics;

    protected int panicCount;
    protected @Nullable String panicReason;
    private SchedulingExecutor executor;
    private Closeable panicResetSchedule;
    private @Nullable Closeable backoffResetSchedule;
    private @Nullable GraphRunner graphRunner;

    /// @param meterRegistry receives the [GraphMetrics] of this server's graphs. The `graph` tag of the timers is the simple name of this server's class.
    protected BaseGraphBasedServer(Provider<SchedulingExecutor> executorProvider,
                                   CurrentDateTimeProvider timeProvider,
                                   DoubleSupplier backoffRng,
                                   MeterRegistry meterRegistry) {
        this.executorProvider = checkNotNull(executorProvider);
        this.timeProvider = checkNotNull(timeProvider);
        reinitBackoff = new ExponentialBackOff.Builder()
                .setInitialIntervalMillis(INITIAL_REINIT_DELAY.toMillis())
                .setMultiplier(1.5)
                .setMaxIntervalMillis(MAX_REINIT_INTERVAL.toMillis())
                .setMaxElapsedTimeMillis(MAX_PANICKING_PERIOD_MILLIS)
                .setNanoClock(timeProvider)
                .setRng(backoffRng)
                .build();
        graphMetrics = new GraphMetrics(meterRegistry, getClass().getSimpleName());
    }

    @Override
    protected final void doStart() {
        executor = executorProvider.get();
        doStart0();
        executor.execute("create graph", () -> ifNotStopped(this::createGraphOrPanic));
    }

    protected final SchedulingExecutor executor() {
        return executor;
    }

    protected void doStart0() {
    }

    @Override
    protected final void doStop() {
        doStop0();
        // Hand the graph teardown to the executor and return: it runs on the executor's own thread, before the executor is closed, because the executor is
        // registered ahead of this server and therefore closed after it. Waiting here would deadlock whenever this server is stopped from a task already
        // running on that executor; a wave still queued behind this one instead finds the component stopped and returns without running.
        executor.execute(name(), this::stopSync);
    }

    protected final void stopSync() {
        try {
            closeSafelyIfNotNull(logger, panicResetSchedule);
            closeSafelyIfNotNull(logger, nodes.reversed());
            // Cleared so a repeat call closes nothing twice: an owner that both stops and closes this server runs this method more than once.
            nodes.clear();
            closeGraphRunner();
        } catch (RuntimeException e) {
            logger.warn("Failed closing graph", e);
        }
    }

    protected void doStop0() {
    }

    /// Creates the nodes of a new graph and passes each to `registrator`. Once every node is registered, this server runs a wave that calls
    /// [BaseServerNode#doWave()] on every node.
    protected abstract void createNodes(GraphRunner graphRunner, NodeRegistrator registrator);

    protected abstract void recordState();

    protected final boolean graphActive() {
        return graphRunner != null;
    }

    /// Timestamp subclasses should use when recording state from inside a post-wave hook.
    ///
    /// @return the most recently started wave's time when a wave has run (so multiple recorders fired from the same hook share an instant) or `null` if no
    /// graph waves ever run
    protected final @Nullable Instant lastWaveTime() {
        return EvenMoreObjects.mapIfNotNull(graphRunner, r -> r.graph().lastWaveTime());
    }

    /// Decides whether this server builds a new graph after a panic. Runs once per panic, before the graph is closed; a throw counts as `true`.
    ///
    /// @param message the panic's description; `null` when `cause` alone describes it
    /// @param cause   the failure behind the panic; `null` when `message` alone describes it
    /// @return `true` to build a new graph after the re-init delay; `false` to leave this server without a graph until it stops
    /// @implSpec A server whose graph is too expensive to build again after each panic should extend [BasePanicPassingGraphBasedServer] instead of
    ///           overriding this method.
    protected boolean handlePanic(@Nullable String message, @Nullable Throwable cause) {
        return true;
    }

    private void createGraph() {
        logger.info("Creating graph");
        // Armed first so that a panic anywhere below, including one raised synchronously while scheduling the first wave, cancels it in reset().
        backoffResetSchedule = executor.schedule(HEALTHY_PERIOD_BEFORE_BACKOFF_RESET, () -> {
            logger.debug("{} without panic - resetting re-init backoff", HEALTHY_PERIOD_BEFORE_BACKOFF_RESET);
            backoffResetSchedule = null;
            reinitBackoff.reset();
        });
        var graph = new Graph(name(), timeProvider, graphMetrics, this::panic);
        graphRunner = new GraphRunner(graph, executor) {

            @Override
            protected void doRunWaves(String triggeredBy) {
                ifNotStopped(() -> {
                    if (isClosed()) {
                        logger.debug("Not starting new wave as closed");
                        return;
                    }
                    if (panicReason != null) {
                        logger.debug("Not starting new wave as in panic");
                        return;
                    }
                    logger.debug("New wave triggered at least by {}", triggeredBy);
                    graph().runWaves();
                    try {
                        if (graph().isClosedPlain()) {
                            // A panic in a wave closed the graph. recordStateTimer() times only the recordState() calls that follow completed waves.
                            recordState();
                        } else {
                            long startNanos = timeProvider.nanoTime();
                            recordState();
                            graphMetrics.recordStateTimer().record(timeProvider.nanoTime() - startNanos, NANOSECONDS);
                        }
                    } catch (RuntimeException e) {
                        panic("Failed to record state", e);
                    }
                });
            }

            @Override
            protected void onPanic(@Nullable String message, @Nullable Throwable cause) {
                BaseGraphBasedServer.this.panic(message, cause);
            }
        };

        logger.debug("Creating nodes");
        createNodes(graphRunner, this::addNode);
        logger.debug("{} node(s) created, registering them in graph", nodes.size());
        nodes.forEach(ServerNode::registerInGraph);
        logger.debug("{} node(s) registered in graph", nodes.size());
        graphRunner.scheduleNewWave("Nodes registered");
    }

    private void createGraphOrPanic() {
        try {
            createGraph();
        } catch (RuntimeException e) {
            panic(e);
        }
    }

    private <T extends ServerNode> T addNode(T node) {
        nodes.add(node);
        return node;
    }

    private void logState(String when) {
        nodes.forEach(node -> node.logState(when));
    }

    private void panic(RuntimeException e) {
        logger.info("Panic", e);
        panic(null, e);
    }

    private void panic(@Nullable String message, @Nullable Throwable cause) {
        String composedReason;
        if (message != null && cause != null) {
            composedReason = message + ": " + humanReadableMessage(cause);
        } else if (message != null) {
            composedReason = message;
        } else if (cause != null) {
            composedReason = humanReadableMessage(cause);
        } else {
            composedReason = "Reason unknown";
        }
        if (panicReason != null) {
            logger.info("Additional panic  while in panic state [{}], ignoring new panic [{}]", panicReason, composedReason);
        } else {
            boolean graphRecreationWanted = true;
            try {
                logger.info("Panic: {}, resetting", composedReason);
                panicReason = composedReason;
                graphRecreationWanted = handlePanic(message, cause);
                if (++panicCount == PANIC_COUNT_BEFORE_ALERT) {
                    closeIfNotNull(panicResetSchedule);
                    panicResetSchedule = executor.schedule(Duration.ofHours(1), () -> {
                        logger.debug("1 hour without panic - resetting panic count");
                        panicCount = 0;
                    });
                    logger.error("Panic count reached {}, last reason: {}", PANIC_COUNT_BEFORE_ALERT, composedReason);
                }
                logState("Panic");
                assert graphRunner != null;
                if (!graphRunner.graph().inWave()) {
                    // outside recalc wave, record state manually to capture panic reason
                    recordState();
                }
            } catch (RuntimeException e) {
                logger.error("Panic handling failed", e);
                if (panicReason == null) {
                    panicReason = "Panic handling failed: " + humanReadableMessage(e);
                }
            }
            reset(graphRecreationWanted);
        }
    }

    private void reset(boolean graphRecreationWanted) {
        logger.debug("Closing graph");
        closeGraphRunner();
        nodes.clear();

        if (!graphRecreationWanted) {
            logger.info("Not re-creating the graph, as handlePanic returned false; panic: {}", panicReason);
            return;
        }
        long delayMillis = reinitBackoff.nextBackOffMillis();
        if (delayMillis == BackOff.STOP) {
            logger.info("Panicked for over {} without staying up for {} - giving up re-initialising, last panic: {}",
                        Duration.ofMillis(MAX_PANICKING_PERIOD_MILLIS), HEALTHY_PERIOD_BEFORE_BACKOFF_RESET, panicReason);
            return;
        }
        var delay = Duration.ofMillis(delayMillis);
        logger.info("Will re-init after {}", delay);
        executor.schedule(delay, () -> ifNotStopped(() -> {
            panicReason = null;
            createGraphOrPanic();
        }));
    }

    /// Closes the graph runner and the backoff-reset timer armed with it, in reverse creation order, and forgets both so a repeat call closes neither twice.
    private void closeGraphRunner() {
        closeSafelyIfNotNull(logger, graphRunner, backoffResetSchedule);
        graphRunner = null;
        backoffResetSchedule = null;
    }

    protected interface NodeRegistrator {
        <T extends ServerNode> T register(T node);
    }
}
