package net.yudichev.jiotty.common.graph;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import net.yudichev.jiotty.common.graph.server.BaseGraphBasedServer;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/// A utility for reading and checking the timers of [GraphMetrics].
public final class GraphTimers {
    private GraphTimers() {
    }

    /// @return the timer in `meterRegistry` of the complete waves of the graphs whose timers have the {@value GraphMetrics#TAG_GRAPH} tag `graphTag`
    public static Timer waveTimer(MeterRegistry meterRegistry, String graphTag) {
        return meterRegistry.get(GraphMetrics.WAVE_TIMER_NAME).tags(GraphMetrics.TAG_GRAPH, graphTag).timer();
    }

    /// @return the timer in `meterRegistry` of the node `nodeName` of the graphs whose timers have the {@value GraphMetrics#TAG_GRAPH} tag `graphTag`
    public static Timer nodeTimer(MeterRegistry meterRegistry, String graphTag, String nodeName) {
        return meterRegistry.get(GraphMetrics.NODE_TIMER_NAME).tags(GraphMetrics.TAG_GRAPH, graphTag, GraphMetrics.TAG_NODE, nodeName).timer();
    }

    /// @return the timer in `meterRegistry` of the `recordState()` calls that each [BaseGraphBasedServer] whose timers have the
    ///         {@value GraphMetrics#TAG_GRAPH} tag `graphTag` makes after the waves of the server's graph
    public static Timer recordStateTimer(MeterRegistry meterRegistry, String graphTag) {
        return nodeTimer(meterRegistry, graphTag, GraphMetrics.RECORD_STATE);
    }

    /// Asserts that `timer` has recorded `count` durations with a sum of `totalMillis` milliseconds.
    public static void assertRecorded(Timer timer, long count, double totalMillis) {
        assertThat(timer.count()).as("count of %s", timer.getId()).isEqualTo(count);
        assertThat(timer.totalTime(MILLISECONDS)).as("total time of %s", timer.getId()).isEqualTo(totalMillis);
    }
}
