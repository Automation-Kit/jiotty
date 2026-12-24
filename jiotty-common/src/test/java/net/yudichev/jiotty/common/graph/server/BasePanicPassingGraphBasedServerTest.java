package net.yudichev.jiotty.common.graph.server;

import net.yudichev.jiotty.common.app.RecordingApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.RejectingSchedulingExecutor;
import net.yudichev.jiotty.common.metrics.NoopMeterRegistry;
import net.yudichev.jiotty.common.testutil.LogCapture;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static net.yudichev.jiotty.common.graph.server.BaseGraphBasedServer.HEALTHY_PERIOD_BEFORE_BACKOFF_RESET;
import static net.yudichev.jiotty.common.graph.server.BasePanicPassingGraphBasedServer.defaultPanicReason;
import static org.assertj.core.api.Assertions.assertThat;

class BasePanicPassingGraphBasedServerTest {
    private ProgrammableClock clock;
    private RejectingSchedulingExecutor executor;
    private RecordingApplicationLifecycleControl ownerLifecycleControl;
    private TestServer server;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        executor = new RejectingSchedulingExecutor(clock.createSingleThreadedSchedulingExecutor("test"));
        ownerLifecycleControl = new RecordingApplicationLifecycleControl();
        server = new TestServer();
        server.start();
        clock.tick();
    }

    @Test
    void handlePanic_panicsTheOwnerWithTheMessageAndTheCause_andBuildsNoNewGraph() {
        var cause = new IllegalStateException("disk gone");

        server.runner().panic("write failed", cause);
        clock.advanceTimeAndTick(HEALTHY_PERIOD_BEFORE_BACKOFF_RESET);

        assertThat(ownerLifecycleControl.panics()).singleElement().satisfies(panic -> {
            assertThat(panic.reason()).isEqualTo("write failed");
            assertThat(panic.cause()).isSameAs(cause);
        });
        assertThat(server.createNodesCount).isEqualTo(1);
        assertThat(server.graphIsActive()).isFalse();
    }

    @Test
    void handlePanic_withNoMessage_panicsTheOwnerWithTheServerName() {
        var cause = new IllegalStateException("boom");

        server.runner().panic(null, cause);
        clock.tick();

        assertThat(ownerLifecycleControl.panics()).singleElement().satisfies(panic -> {
            assertThat(panic.reason()).isEqualTo(defaultPanicReason(server.name()));
            assertThat(panic.cause()).isSameAs(cause);
        });
    }

    @Test
    void handlePanic_withNoCause_panicsTheOwnerWithACauseCarryingTheReason() {
        server.runner().panic("disk full", null);
        clock.tick();

        assertThat(ownerLifecycleControl.panics()).singleElement().satisfies(panic -> {
            assertThat(panic.reason()).isEqualTo("disk full");
            assertThat(panic.cause()).hasMessage("disk full");
        });
    }

    @Test
    void handlePanic_logsTheComposedReasonAtInfo() {
        try (var logCapture = LogCapture.capture(server.getClass(), Level.INFO)) {
            server.runner().panic("write failed", new IllegalStateException("disk gone"));
            clock.tick();

            assertThat(logCapture.lines()).anySatisfy(line -> assertThat(line.message()).contains("Passing the panic up")
                                                                                        .contains("write failed")
                                                                                        .contains("disk gone"));
        }
    }

    private final class TestServer extends BasePanicPassingGraphBasedServer {
        final List<GraphRunner> runners = new ArrayList<>();
        int createNodesCount;

        TestServer() {
            super(() -> executor, clock, () -> 0.5, new NoopMeterRegistry(), ownerLifecycleControl);
        }

        GraphRunner runner() {
            return runners.getLast();
        }

        boolean graphIsActive() {
            return graphActive();
        }

        @Override
        protected void createNodes(GraphRunner graphRunner, NodeRegistrator registrator) {
            createNodesCount++;
            runners.add(graphRunner);
        }

        @Override
        protected void recordState() {
        }
    }
}
