package net.yudichev.jiotty.common.graph;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static net.yudichev.jiotty.common.metrics.PrometheusRegistries.createPrometheusRegistry;
import static org.assertj.core.api.Assertions.assertThat;

class GraphMetricsTest {
    private static final String GRAPH = "TestServer";

    private MeterRegistry meterRegistry;
    private GraphMetrics metrics;

    @BeforeEach
    void setUp() {
        meterRegistry = createPrometheusRegistry();
        metrics = new GraphMetrics(meterRegistry, GRAPH);
    }

    @Test
    void waveTimer_hasBucketsBelowOneMillisecond() {
        assertThat(metrics.waveTimer().takeSnapshot().histogramCounts()).anySatisfy(bucket -> assertThat(bucket.bucket(MILLISECONDS)).isLessThan(1.0));
    }

    @Test
    void nodeTimers_haveNoBuckets() {
        assertThat(metrics.nodeTimer("Prices").takeSnapshot().histogramCounts()).isEmpty();
        assertThat(metrics.recordStateTimer().takeSnapshot().histogramCounts()).isEmpty();
    }

    @Test
    void timers_areTaggedByGraphAndNode() {
        Timer nodeTimer = metrics.nodeTimer("Prices");

        assertThat(GraphTimers.nodeTimer(meterRegistry, GRAPH, "Prices")).isSameAs(nodeTimer);
        assertThat(GraphTimers.waveTimer(meterRegistry, GRAPH)).isSameAs(metrics.waveTimer());
        assertThat(GraphTimers.recordStateTimer(meterRegistry, GRAPH)).isSameAs(metrics.recordStateTimer());
    }

    @Test
    void metricsOfOneGraphTag_shareTheirTimers() {
        var sameTagMetrics = new GraphMetrics(meterRegistry, GRAPH);

        assertThat(sameTagMetrics.waveTimer()).isSameAs(metrics.waveTimer());
        assertThat(sameTagMetrics.recordStateTimer()).isSameAs(metrics.recordStateTimer());
        assertThat(sameTagMetrics.nodeTimer("Prices")).isSameAs(metrics.nodeTimer("Prices"));
    }
}
