package net.yudichev.jiotty.common.graph;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.testutil.LogCapture;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.graph.GraphTimers.assertRecorded;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class GraphTest {
    private static final String GRAPH = "TestServer";

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Map<String, TestNode> nodesToTriggerByTriggeringNodeName = new HashMap<>();
    private final Map<String, TestNode> nodesToTriggerWithParentsByTriggeringNodeName = new HashMap<>();
    private final List<String> triggeredNodes = new ArrayList<>();
    private final List<String> afterWaveNodes = new ArrayList<>();
    private final List<String> closedNodes = new ArrayList<>();
    @Mock
    private Consumer<RuntimeException> exceptionHandler;
    private Graph graph;
    private boolean nodeWaveReturnValue = true;
    private TestNode node1;
    private TestNode node2;
    private TestNode node3;
    private TestNode node4;
    private TestNode node5;
    private ProgrammableClock clock;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        clock.advanceTimeAndTick(Duration.ofMinutes(5));
        graph = new Graph("server-1", clock, new GraphMetrics(meterRegistry, GRAPH), exceptionHandler);
    }

    static void generatePermutations(List<Integer> current, Set<Integer> remaining, List<List<Integer>> result) {
        if (remaining.isEmpty()) {
            result.add(new ArrayList<>(current));
            return;
        }

        for (Integer num : new ArrayList<>(remaining)) {
            current.add(num);
            Set<Integer> nextRemaining = new HashSet<>(remaining);
            nextRemaining.remove(num);
            generatePermutations(current, nextRemaining, result);
            current.removeLast();
        }
    }

    static Stream<List<Integer>> graphStructure() {
        List<Integer> nums = List.of(0, 1, 2, 3, 4);
        List<List<Integer>> result = new ArrayList<>();
        generatePermutations(new ArrayList<>(), new HashSet<>(nums), result);
        return result.stream();
    }

    @ParameterizedTest
    @MethodSource
    void graphStructure(List<Integer> subscriptionOrder) {
        createNodes(subscriptionOrder);
        graph.runWaves();
        // initially everything is triggered once
        assertThat(triggeredNodes).containsExactly("1", "5", "2", "4", "3");
        triggeredNodes.clear();

        node1.trigger();
        node5.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "5", "2", "4", "3");

        triggeredNodes.clear();
        node1.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "2", "4", "3");

        triggeredNodes.clear();
        node5.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("5", "3");

        triggeredNodes.clear();
        node2.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("2");

        triggeredNodes.clear();
        node4.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("4", "3");

        triggeredNodes.clear();
        node3.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("3");

        nodeWaveReturnValue = false;

        triggeredNodes.clear();
        node1.trigger();
        node5.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "5");

        triggeredNodes.clear();
        node1.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1");

        triggeredNodes.clear();
        node5.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("5");

        triggeredNodes.clear();
        node2.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("2");

        triggeredNodes.clear();
        node4.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("4");

        triggeredNodes.clear();
        node3.trigger();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("3");

        triggeredNodes.clear();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).isEmpty();
    }

    @Test
    void nodesTriggeringOtherNodesInWave() {
        createNodes();
        assertThat(graph.wave()).isFalse();
        triggeredNodes.clear();

        willTrigger("4", node1);
        node4.trigger();
        assertThat(graph.wave()).isTrue();
        assertThat(triggeredNodes).containsExactly("4", "3");
        triggeredNodes.clear();
        clearTriggers();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "2", "4", "3");
        triggeredNodes.clear();

        willTrigger("3", node5);
        willTrigger("5", node3);
        node5.trigger();
        assertThat(graph.wave()).isTrue();
        assertThat(triggeredNodes).containsExactly("5", "3");
        triggeredNodes.clear();
        clearTriggers();

        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("5", "3");
        triggeredNodes.clear();
        clearTriggers();
    }

    @Test
    void nodeCanTriggerItselfForTheNextWave() {
        nodeWaveReturnValue = false;
        node1 = graph.registerNode("1", new TestNode("1"));
        assertThat(graph.wave()).isFalse();
        triggeredNodes.clear();

        willTrigger("1", node1);
        node1.trigger();
        assertThat(graph.wave()).isTrue();
        assertThat(triggeredNodes).containsExactly("1");

        triggeredNodes.clear();
        clearTriggers();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1");
    }

    @Test
    void nodesTriggeringOthersWithParentsAndNodeWaveReturningFalse() {
        nodeWaveReturnValue = false;

        createNodes();
        assertThat(graph.wave()).isFalse();
        triggeredNodes.clear();

        // 2 requests that 3 be triggered with 3's parents. Of 3 and 3's parents, the nodes ranked lower than the executed node 2 run in the same wave:
        // 4 and 3. 1 and 5 are scheduled for the next wave.
        willTriggerWithParents("2", node3);
        node2.trigger();
        assertThat(graph.wave()).isTrue();
        assertThat(triggeredNodes).containsExactly("2", "4", "3");
        triggeredNodes.clear();
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "5");
    }

    @Test
    void nodesTriggeringOthersWithParentsAndNodeWaveReturningTrue() {
        nodeWaveReturnValue = true;

        createNodes();
        assertThat(graph.wave()).isFalse();
        triggeredNodes.clear();

        // 2 requests that 3 be triggered with 3's parents. Of 3 and 3's parents, the nodes ranked lower than the executed node 2 run in the same wave:
        // 4 and 3. 1 and 5 are scheduled for the next wave.
        willTriggerWithParents("2", node3);
        node2.trigger();
        assertThat(graph.wave()).isTrue();
        assertThat(triggeredNodes).containsExactly("2", "4", "3");
        triggeredNodes.clear();
        clearTriggers();

        // in this wave, 1 and 5 are scheduled, but since they resurnt true from the wave(), the whole graph is executed
        assertThat(graph.wave()).isFalse();
        assertThat(triggeredNodes).containsExactly("1", "5", "2", "4", "3");
    }

    @Test
    void failsIfCycle() {
        node1 = graph.registerNode("1", new TestNode("1"));
        node2 = graph.registerNode("2", new TestNode("2"));
        node3 = graph.registerNode("3", new TestNode("3"));

        /*
         1 -> 2 -> 3 -> 1
         */
        node1.subscribeTo(node2);
        node2.subscribeTo(node3);
        assertThatThrownBy(() -> node3.subscribeTo(node1)).hasMessageContaining("cycle");
    }

    @Test
    void afterWaveCalledForEveryNodeTriggeredInWave() {
        createNodes();
        assertThat(graph.wave()).isFalse();
        // afterWave is called for every node triggered in the wave, in the same order they were waved
        assertThat(afterWaveNodes).containsExactlyElementsOf(triggeredNodes);
        verifyNoInteractions(exceptionHandler);
    }

    @Test
    void afterWaveExceptionIsRoutedToExceptionHandlerAndStopsWaves() {
        createNodes();
        var failure = new RuntimeException("afterWave failed");
        node2.afterWaveFailure = failure;

        // an exception in afterWave() is handled exactly like in any other node method: passed to the handler and the waves stop
        assertThat(graph.wave()).isFalse();
        verify(exceptionHandler).accept(failure);
    }

    @Test
    void afterWaveNotCalledWhenNodeWaveThrows() {
        createNodes();
        var failure = new RuntimeException("wave failed");
        node4.waveFailure = failure;

        assertThat(graph.wave()).isFalse();
        verify(exceptionHandler).accept(failure);
        // wave() failed, so the node lifecycle is broken: afterWave() must not be called on any node
        assertThat(afterWaveNodes).isEmpty();
    }

    @Test
    void closeClosesNodesInReverseRegistrationOrder() {
        createNodes();
        graph.runWaves();

        graph.close();

        assertThat(closedNodes).containsExactly("5", "4", "3", "2", "1");
    }

    @Test
    void wave_recordsTheWaveAndAfterWaveTimeOfEachNode_andTheirSumAsTheWaveTime() {
        graph.registerNode("a", new TimedNode(Duration.ofMillis(3), Duration.ofMillis(4)));
        graph.registerNode("b", new TimedNode(Duration.ofMillis(10), Duration.ofMillis(20)));

        graph.runWaves();

        assertRecorded(GraphTimers.nodeTimer(meterRegistry, GRAPH, "a"), 1, 7);
        assertRecorded(GraphTimers.nodeTimer(meterRegistry, GRAPH, "b"), 1, 30);
        assertRecorded(GraphTimers.waveTimer(meterRegistry, GRAPH), 1, 37);
    }

    @Test
    void wave_recordsNothingForANodeThatWasNotTriggered() {
        TimedNode nodeA = graph.registerNode("a", new TimedNode(Duration.ofMillis(3), Duration.ZERO));
        graph.registerNode("b", new TimedNode(Duration.ofMillis(10), Duration.ZERO));
        graph.runWaves();

        nodeA.trigger();
        graph.runWaves();

        assertRecorded(GraphTimers.nodeTimer(meterRegistry, GRAPH, "a"), 2, 6);
        assertRecorded(GraphTimers.nodeTimer(meterRegistry, GRAPH, "b"), 1, 10);
        assertRecorded(GraphTimers.waveTimer(meterRegistry, GRAPH), 2, 16);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void waveThatThrows_recordsNothing(boolean inAfterWave) {
        graph.registerNode("a", new TimedNode(Duration.ofMillis(3), Duration.ZERO));
        TimedNode failingNode = graph.registerNode("b", new TimedNode(Duration.ofMillis(10), Duration.ZERO));
        Runnable failingAction = () -> {
            throw new IllegalStateException("node failed");
        };
        if (inAfterWave) {
            failingNode.afterWaveAction = failingAction;
        } else {
            failingNode.waveAction = failingAction;
        }

        graph.runWaves();

        verify(exceptionHandler).accept(any(IllegalStateException.class));
        assertNothingRecorded("a", "b");
    }

    @Test
    void waveInWhichANodeClosesTheGraph_recordsNothing() {
        TimedNode closingNode = graph.registerNode("a", new TimedNode(Duration.ofMillis(3), Duration.ZERO));
        closingNode.waveAction = graph::close;

        graph.wave();

        assertNothingRecorded("a");
        verifyNoInteractions(exceptionHandler);
    }

    @Test
    void slowWave_logsTheGraphAndItsThreeSlowestNodes() {
        graph.registerNode("ReadyBy", new TimedNode(Duration.ofMillis(40), Duration.ZERO));
        graph.registerNode("Prices", new TimedNode(Duration.ofMillis(800), Duration.ofMillis(100)));
        graph.registerNode("CarState", new TimedNode(Duration.ofMillis(10), Duration.ZERO));
        graph.registerNode("ChargeSchedule", new TimedNode(Duration.ofMillis(210), Duration.ZERO));

        assertThat(runWaveAndCaptureInfoLines())
                .containsExactly("[server-1] Slow wave 1: 1160 ms, slowest nodes: Prices 900 ms, ChargeSchedule 210 ms, ReadyBy 40 ms");
    }

    @ParameterizedTest
    @MethodSource
    void wave_isLoggedWhenItTakesAtLeastTheSlowWaveThreshold(Duration waveDuration, int expectedLineCount) {
        graph.registerNode("a", new TimedNode(waveDuration, Duration.ZERO));

        assertThat(runWaveAndCaptureInfoLines()).hasSize(expectedLineCount);
    }

    static Stream<Arguments> wave_isLoggedWhenItTakesAtLeastTheSlowWaveThreshold() {
        return Stream.of(arguments(Graph.SLOW_WAVE_THRESHOLD, 1),
                         arguments(Graph.SLOW_WAVE_THRESHOLD.minusNanos(1), 0));
    }

    private List<String> runWaveAndCaptureInfoLines() {
        try (LogCapture logCapture = LogCapture.capture(Graph.class, Level.INFO)) {
            graph.wave();
            return logCapture.lines().stream().map(LogCapture.CapturedLine::message).toList();
        }
    }

    private void assertNothingRecorded(String... nodeNames) {
        assertRecorded(GraphTimers.waveTimer(meterRegistry, GRAPH), 0, 0);
        for (String nodeName : nodeNames) {
            assertRecorded(GraphTimers.nodeTimer(meterRegistry, GRAPH, nodeName), 0, 0);
        }
    }

    private void clearTriggers() {
        nodesToTriggerByTriggeringNodeName.clear();
        nodesToTriggerWithParentsByTriggeringNodeName.clear();
    }

    private void willTrigger(String source, TestNode dest) {
        nodesToTriggerByTriggeringNodeName.put(source, dest);
    }

    private void willTriggerWithParents(String source, TestNode dest) {
        nodesToTriggerWithParentsByTriggeringNodeName.put(source, dest);
    }

    private void createNodes() {
        createNodes(List.of(0, 1, 2, 3, 4));
    }

    private void createNodes(List<Integer> subscriptionOrder) {
        /*
        1---    5
       / \  \ /
      2   4  |
           \/
            3
         */
        node1 = graph.registerNode("1", new TestNode("1"));
        node2 = graph.registerNode("2", new TestNode("2"));
        node3 = graph.registerNode("3", new TestNode("3"));
        node4 = graph.registerNode("4", new TestNode("4"));
        node5 = graph.registerNode("5", new TestNode("5"));

        List<Runnable> subscriptions = List.of(() -> node2.subscribeTo(node1),
                                               () -> node4.subscribeTo(node1),
                                               () -> node3.subscribeTo(node4),
                                               () -> node3.subscribeTo(node1),
                                               () -> node3.subscribeTo(node5));
        subscriptionOrder.forEach(i -> subscriptions.get(i).run());
    }

    /// A node whose [#wave()] and [#afterWave()] each advance the clock by a given duration.
    private final class TimedNode extends BaseNode {
        private final Duration waveDuration;
        private final Duration afterWaveDuration;
        private Runnable waveAction = () -> {};
        private Runnable afterWaveAction = () -> {};

        TimedNode(Duration waveDuration, Duration afterWaveDuration) {
            this.waveDuration = checkNotNull(waveDuration);
            this.afterWaveDuration = checkNotNull(afterWaveDuration);
        }

        @Override
        public boolean wave() {
            clock.advanceTime(waveDuration);
            waveAction.run();
            return false;
        }

        @Override
        public void afterWave() {
            clock.advanceTime(afterWaveDuration);
            afterWaveAction.run();
        }
    }

    private class TestNode extends BaseNode {
        private final String name;
        private @Nullable RuntimeException waveFailure;
        private @Nullable RuntimeException afterWaveFailure;

        public TestNode(String name) {
            this.name = name;
        }

        @Override
        public void initialise() {
            assertThat(nodeContext().node()).isSameAs(this);
            assertThat(nodeContext().name()).isEqualTo(name);
            assertThat(nodeContext().graph()).isSameAs(graph);
        }

        @Override
        public boolean wave() {
            assertThat(nodeContext().graph().waveTime()).isEqualTo(clock.currentInstant());
            triggeredNodes.add(name);
            if (waveFailure != null) {
                throw waveFailure;
            }
            TestNode nodeToTrigger = nodesToTriggerByTriggeringNodeName.get(name);
            if (nodeToTrigger != null) {
                assertThat(nodeToTrigger.trigger()).isTrue();
                assertThat(nodeToTrigger.trigger()).isFalse();
            }
            TestNode nodeToTriggerWithParents = nodesToTriggerWithParentsByTriggeringNodeName.get(name);
            if (nodeToTriggerWithParents != null) {
                assertThat(nodeToTriggerWithParents.triggerMeAndParents()).isTrue();
                assertThat(nodeToTriggerWithParents.triggerMeAndParents()).isFalse();
            }
            return nodeWaveReturnValue;
        }

        @Override
        public void afterWave() {
            afterWaveNodes.add(name);
            if (afterWaveFailure != null) {
                throw afterWaveFailure;
            }
        }

        @Override
        public void close() {
            closedNodes.add(name);
        }
    }
}
