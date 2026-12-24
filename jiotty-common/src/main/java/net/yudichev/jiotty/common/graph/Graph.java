package net.yudichev.jiotty.common.graph;

import com.google.common.annotations.VisibleForTesting;
import io.micrometer.core.instrument.Timer;
import net.yudichev.jiotty.common.lang.BaseIdempotentCloseable;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.metrics.NoopMeterRegistry;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.ThreadContext;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

public class Graph extends BaseIdempotentCloseable {
    private static final Logger logger = LogManager.getLogger(Graph.class);

    /// A wave that takes at least this long is logged at INFO with the wave's slowest nodes.
    @VisibleForTesting
    static final Duration SLOW_WAVE_THRESHOLD = Duration.ofMillis(500);

    private static final Comparator<NodeState> SLOWEST_IN_LAST_WAVE_FIRST = Comparator.comparingLong(NodeState::nanosInLastWave).reversed();

    private final TreeSet<NodeState> nodesPendingTrigger = new TreeSet<>(Comparator.comparing(NodeState::rank).thenComparing(NodeState::id));
    private final List<NodeState> nodesTriggeredInWave = new ArrayList<>();
    private final IdentityHashMap<Node, NodeState> statesByNode = new IdentityHashMap<>();
    private final List<NodeState> statesInRegistrationOrder = new ArrayList<>();
    private final String name;
    private final CurrentDateTimeProvider timeProvider;
    private final GraphMetrics metrics;
    private final Consumer<RuntimeException> exceptionHandler;
    private final Set<NodeState> nodesNeedingReRanking = new HashSet<>();
    private final AtomicReference<Thread> callerThread = new AtomicReference<>();
    private int nodeIdGenerator;
    private @Nullable Instant waveTime;
    private @Nullable Instant lastWaveTime;
    private int waveId;

    /// Creates a graph that records no metrics.
    public Graph(CurrentDateTimeProvider timeProvider, Consumer<RuntimeException> exceptionHandler) {
        this("graph", timeProvider, new GraphMetrics(new NoopMeterRegistry(), "graph"), exceptionHandler);
    }

    /// @param name identifies this graph in the log, among the graphs that run on the same thread
    public Graph(String name, CurrentDateTimeProvider timeProvider, GraphMetrics metrics, Consumer<RuntimeException> exceptionHandler) {
        this.name = checkNotNull(name);
        this.timeProvider = checkNotNull(timeProvider);
        this.metrics = checkNotNull(metrics);
        this.exceptionHandler = checkNotNull(exceptionHandler);
    }

    /// Registers `node` and calls [NodeContext#triggerInNextWave()] for `node`, so that the next wave calls [Node#wave()] on `node` whether or not a parent
    /// of `node` has changed. Closing this graph closes the registered nodes in reverse registration order.
    ///
    /// @param <T>  the type of `node`, and of the node that this method returns
    /// @param name the name of `node` in the log, and a metric tag; must come from a fixed set, must not contain an id or personal data, and must not be
    ///             {@value GraphMetrics#RECORD_STATE}
    public <T extends Node> T registerNode(String name, T node) {
        checkState(!isClosed(), "Closed");
        assertCallingThreadConsistent();
        checkState(!inWave(), "Cannot register nodes in-wave");
        var nodeState = new NodeState(name, node);
        checkArgument(statesByNode.putIfAbsent(node, nodeState) == null, "Node already registered: %s", node);
        statesInRegistrationOrder.add(nodeState);
        nodeState.initialise();
        return node;
    }

    @SuppressWarnings("StatementWithEmptyBody")
    public void runWaves() {
        checkState(!isClosed(), "Closed");
        while (wave()) ;
    }

    public final Instant waveTime() {
        assertCallingThreadConsistent();
        return checkNotNull(waveTime, "not in wave");
    }

    /// Time of the most recently started wave, or `null` if no wave has ever run. Unlike [#waveTime()] this remains readable after the wave finishes, so
    /// post-wave hooks can timestamp their work with the same instant the wave used internally.
    public final @Nullable Instant lastWaveTime() {
        assertCallingThreadConsistent();
        return lastWaveTime;
    }

    public final int waveId() {
        assertCallingThreadConsistent();
        return waveId;
    }

    public final boolean inWave() {
        assertCallingThreadConsistent();
        return waveTime != null;
    }

    @Override
    protected void doClose() {
        assertCallingThreadConsistent();
        nodesPendingTrigger.clear();
        nodesTriggeredInWave.clear();
        nodesNeedingReRanking.clear();
        Closeable.closeSafelyIfNotNull(logger, statesInRegistrationOrder.reversed());
    }

    boolean wave() {
        assertCallingThreadConsistent();
        checkState(!inWave(), "recursive call to wave()");

        if (nodesPendingTrigger.isEmpty()) {
            return false;
        }
        waveId++;
        assert setWaveIdInMdc();
        waveTime = lastWaveTime = timeProvider.currentInstant();
        NodeState currentNode = nodesPendingTrigger.first();
        long startNanos = timeProvider.nanoTime();
        long lastReadingNanos = startNanos;
        try {
            do {
                nodesTriggeredInWave.add(currentNode);
                nodesPendingTrigger.remove(currentNode);
                boolean stateModified = currentNode.node.wave();
                if (stateModified) {
                    // mark all children as pending trigger
                    currentNode.children.forEach(NodeState::triggerInNextWave);
                }
                long nanoTime = timeProvider.nanoTime();
                currentNode.nanosInLastWave = nanoTime - lastReadingNanos;
                lastReadingNanos = nanoTime;
                currentNode = nodesPendingTrigger.higher(currentNode);
            } while (currentNode != null);
            for (NodeState nodeState : nodesTriggeredInWave) {
                nodeState.node.afterWave();
                long nanoTime = timeProvider.nanoTime();
                nodeState.nanosInLastWave += nanoTime - lastReadingNanos;
                lastReadingNanos = nanoTime;
            }
            // A node can panic the graph without throwing, which closes this graph and clears nodesTriggeredInWave.
            if (!isClosedPlain()) {
                recordWaveDuration(lastReadingNanos - startNanos);
            }
        } catch (RuntimeException e) {
            try {
                exceptionHandler.accept(e);
            } catch (RuntimeException ex) {
                logger.warn("Exception in exception handler", e);
            }
            // exception stops the waves
            return false;
        } finally {
            assert clearWaveIdInMdc();
            waveTime = null;
            if (logger.isDebugEnabled()) {
                logger.debug("Wave {}: nodes triggered: {}, nodes pending: {}",
                             waveId, new ArrayList<>(nodesTriggeredInWave), new ArrayList<>(nodesPendingTrigger));
            }
            nodesTriggeredInWave.clear();
        }
        return !nodesPendingTrigger.isEmpty();
    }

    /// Asserts that this graph is called on the same thread every time: the thread of its first call.
    public void assertCallingThreadConsistent() {
        var currentThread = Thread.currentThread();
        boolean justAssignedThread = callerThread.compareAndSet(null, currentThread);
        assert justAssignedThread || callerThread.getOpaque() == currentThread
                : "graph called on multiple threads: " + callerThread.getOpaque() + " and " + currentThread;
    }

    private void recordWaveDuration(long waveNanos) {
        for (NodeState nodeState : nodesTriggeredInWave) {
            nodeState.timer.record(nodeState.nanosInLastWave, NANOSECONDS);
        }
        metrics.waveTimer().record(waveNanos, NANOSECONDS);
        if (waveNanos >= SLOW_WAVE_THRESHOLD.toNanos()) {
            logSlowWave(waveNanos);
        }
    }

    private void logSlowWave(long waveNanos) {
        // nodesTriggeredInWave stays in execution order for the log line that ends the wave
        List<NodeState> nodesByDuration = new ArrayList<>(nodesTriggeredInWave);
        nodesByDuration.sort(SLOWEST_IN_LAST_WAVE_FIRST);
        var slowestNodes = new StringBuilder(128);
        int slowestNodeCount = Math.min(3, nodesByDuration.size());
        for (int i = 0; i < slowestNodeCount; i++) {
            if (i > 0) {
                slowestNodes.append(", ");
            }
            NodeState nodeState = nodesByDuration.get(i);
            slowestNodes.append(nodeState.name).append(' ').append(NANOSECONDS.toMillis(nodeState.nanosInLastWave)).append(" ms");
        }
        logger.info("[{}] Slow wave {}: {} ms, slowest nodes: {}", name, waveId, NANOSECONDS.toMillis(waveNanos), slowestNodes);
    }

    private boolean setWaveIdInMdc() {
        ThreadContext.put("waveId", '[' + Integer.toString(waveId) + ']');
        return true;
    }

    private static boolean clearWaveIdInMdc() {
        ThreadContext.remove("waveId");
        return true;
    }

    private void reRank() {
        // if nodesPendingTrigger is not empty, need to rebuild it as mutating ranks in-place will break the sorting
        List<NodeState> nodesPendingTriggerCopy = null;
        if (!nodesPendingTrigger.isEmpty()) {
            nodesPendingTriggerCopy = new ArrayList<>(nodesPendingTrigger);
            nodesPendingTrigger.clear();
        }

        while (!nodesNeedingReRanking.isEmpty()) {
            Iterator<NodeState> iterator = nodesNeedingReRanking.iterator();
            while (iterator.hasNext()) {
                NodeState nodeState = iterator.next();
                assert nodeState.rank <= 0 : "nodesNeedingReRanking contains node with final rank";
                assert !nodeState.parents.isEmpty() : "asked to re-rank node with no parents";
                boolean allParentsHaveFinalRank = true;
                for (NodeState parent : nodeState.parents) {
                    if (parent.rank != 0) {
                        nodeState.rank = Math.min(-Math.abs(parent.rank) - 1, nodeState.rank);
                    }
                    if (parent.rank <= 0) {
                        allParentsHaveFinalRank = false;
                    }
                }
                if (allParentsHaveFinalRank) {
                    // finalise our rank too
                    assert nodeState.rank < 0;
                    nodeState.rank = -nodeState.rank;
                    iterator.remove();
                }
            }
        }

        if (nodesPendingTriggerCopy != null) {
            nodesPendingTrigger.addAll(nodesPendingTriggerCopy);
        }
    }

    private final class NodeState extends BaseIdempotentCloseable implements NodeContext {
        private final List<NodeState> parents = new ArrayList<>();
        private final List<NodeState> children = new ArrayList<>();
        private final String name;
        private final Node node;
        private final int id;
        private final Timer timer;
        /// How long [Node#wave()] and [Node#afterWave()] took together in the most recent wave in which this node ran.
        private long nanosInLastWave;
        /// @implSpec negative -> non-final in process of computing, 0 - invalid and needs re-ranking, positive - final ranked
        private int rank = 1; // node that jas just been created has a rank of 1 (as no parents)

        public NodeState(String name, Node node) {
            this.name = checkNotNull(name);
            this.node = checkNotNull(node);
            id = nodeIdGenerator++;
            timer = metrics.nodeTimer(name);
        }

        public void initialise() {
            node.initialise(this);
            // always trigger on init to calculate initial state
            triggerInNextWave();
        }

        @Override
        public NodeContext subscribeTo(Node node) {
            assertCallingThreadConsistent();
            checkState(!inWave(), "Cannot subscribe in-wave");
            NodeState parent = statesByNode.get(node);
            checkArgument(parent != null, "Node %s is not registered", node);

            checkArgument(!parents.contains(parent), "Dependency %s -> %s already exists", this, parent);
            parents.add(parent);
            markAsNeedReranking();
            parent.children.add(this);

            Set<NodeState> visitedNodes = new HashSet<>(statesByNode.size());
            forAllChildrenRecursively(nodeState -> {
                if (!visitedNodes.add(nodeState)) {
                    // undo the effects of the whole method
                    parents.remove(parent);
                    parent.children.remove(this);
                    throw new IllegalArgumentException("Adding dependency " + this + " -> " + parent + " creates a cycle involving node " + nodeState);
                }
                nodeState.markAsNeedReranking();
            });

            reRank();

            return this;
        }

        @Override
        public Node node() {
            assertCallingThreadConsistent();
            return node;
        }

        public int rank() {
            return rank;
        }

        public int id() {
            return id;
        }

        public long nanosInLastWave() {
            return nanosInLastWave;
        }

        @Override
        public String name() {
            assertCallingThreadConsistent();
            return name;
        }

        @Override
        public boolean triggerInNextWave() {
            assertCallingThreadConsistent();
            return nodesPendingTrigger.add(this);
        }

        @Override
        public boolean triggerMeAndParentsInNextWave() {
            boolean triggered = triggerInNextWave();
            for (NodeState parent : parents) {
                triggered |= parent.triggerMeAndParentsInNextWave();
            }
            return triggered;
        }

        @Override
        public Graph graph() {
            assertCallingThreadConsistent();
            return Graph.this;
        }

        @Override
        public String toString() {
            return name;
        }

        @Override
        protected void doClose() {
            node.close();
        }

        private void markAsNeedReranking() {
            rank = 0;
            nodesNeedingReRanking.add(this);
        }

        private void forAllChildrenRecursively(Consumer<NodeState> consumer) {
            for (NodeState child : children) {
                consumer.accept(child);
                child.forAllChildrenRecursively(consumer);
            }
        }
    }
}
