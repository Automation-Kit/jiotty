package net.yudichev.jiotty.common.graph;

import com.google.common.annotations.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.yudichev.jiotty.common.graph.server.BaseGraphBasedServer;

import java.time.Duration;

import static com.google.common.base.Preconditions.checkNotNull;

/// The timers of a graph's waves. The timers make visible a graph whose waves block or slow the graph's thread, and the node that takes the time.
///
/// Instances with the same registry and the same {@value #TAG_GRAPH} tag share their timers. The timers stay registered after a graph is closed.
public final class GraphMetrics {
    @VisibleForTesting
    static final String NODE_TIMER_NAME = "graph_node_seconds";
    @VisibleForTesting
    static final String WAVE_TIMER_NAME = "graph_wave_seconds";
    @VisibleForTesting
    static final String TAG_GRAPH = "graph";
    @VisibleForTesting
    static final String TAG_NODE = "node";
    /// The {@value #TAG_NODE} tag of [#recordStateTimer()].
    @VisibleForTesting
    static final String RECORD_STATE = "recordState";
    /// The upper bound of the smallest bucket. Most waves are shorter than Micrometer's default of one millisecond.
    private static final Duration SMALLEST_WAVE_BUCKET = Duration.ofNanos(100_000);

    private final MeterRegistry meterRegistry;
    private final String graphTag;
    private final Timer waveTimer;
    private final Timer recordStateTimer;

    /// @param graphTag the {@value #TAG_GRAPH} tag of every timer; must come from a fixed set, and must not contain an id or personal data
    public GraphMetrics(MeterRegistry meterRegistry, String graphTag) {
        this.meterRegistry = checkNotNull(meterRegistry);
        this.graphTag = checkNotNull(graphTag);
        waveTimer = Timer.builder(WAVE_TIMER_NAME)
                         .tags(TAG_GRAPH, graphTag)
                         .publishPercentileHistogram()
                         .minimumExpectedValue(SMALLEST_WAVE_BUCKET)
                         .register(meterRegistry);
        recordStateTimer = nodeTimer(RECORD_STATE);
    }

    /// @return the timer of the `recordState()` calls that a [BaseGraphBasedServer] makes after the graph's waves
    public Timer recordStateTimer() {
        return recordStateTimer;
    }

    /// @return the timer of the complete waves. The duration of a wave is the sum of the durations that the wave adds to the timers of [#nodeTimer].
    Timer waveTimer() {
        return waveTimer;
    }

    /// @param nodeName the {@value #TAG_NODE} tag; must come from a fixed set, must not contain an id or personal data, and must not be
    ///                 {@value #RECORD_STATE}
    /// @return the timer of the node's waves. The duration of [Node#wave()] and the duration of [Node#afterWave()] in one wave are recorded as one sum.
    Timer nodeTimer(String nodeName) {
        return meterRegistry.timer(NODE_TIMER_NAME, TAG_GRAPH, graphTag, TAG_NODE, nodeName);
    }
}
