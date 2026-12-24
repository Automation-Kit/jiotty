package net.yudichev.jiotty.common.graph.server;

import com.google.errorprone.annotations.OverridingMethodsMustInvokeSuper;
import net.yudichev.jiotty.common.graph.BaseNode;
import net.yudichev.jiotty.common.graph.Node;
import net.yudichev.jiotty.common.lang.BaseIdempotentCloseable;
import net.yudichev.jiotty.common.lang.Closeable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;

public abstract class BaseServerNode extends BaseNode implements ServerNode {
    protected final Logger logger = LogManager.getLogger(getClass());
    protected final GraphRunner runner;
    private final String name;
    private final String triggerTaskName;

    private final Map<Integer, Closeable> schedulesById = new HashMap<>();
    private int scheduleIdGenerator;

    protected BaseServerNode(GraphRunner runner) {
        this.runner = checkNotNull(runner);
        name = getClass().getSimpleName();
        triggerTaskName = name + " trigger";
    }

    /// @param name the name of this node in the log, and a metric tag; must come from a fixed set, must not contain an id or personal data, and must not be
    ///             `recordState`
    protected BaseServerNode(GraphRunner runner, String name) {
        this.runner = checkNotNull(runner);
        this.name = checkNotNull(name);
        triggerTaskName = name + " trigger";
    }

    @Override
    public final boolean wave() {
        logState("[" + nodeContext().graph().waveId() + "]PRE-WAVE");
        var result = doWave();
        logState("[" + nodeContext().graph().waveId() + "]POST-WAVE");
        return result;
    }

    @Override
    public void registerInGraph() {
        runner.graph().registerNode(name, this);
    }

    /// Implements [Node#wave()]. The graph calls this method in these waves:
    /// - the first wave after [#registerInGraph()], whether or not a parent has changed;
    /// - each wave in which a parent reports a change;
    /// - each wave that follows a call of [#triggerInNewWave] or [#triggerMeAndParentsInNewWave] for this node.
    ///
    /// @return whether this node's externally visible state, the values that its children can read, changed; `true` makes the graph call [Node#wave()]
    ///         on this node's children in the same wave
    protected abstract boolean doWave();

    protected void triggerMeAndParentsInNewWave(String triggeredBy) {
        triggerInNewWave(triggeredBy, () -> nodeContext().triggerMeAndParentsInNextWave());
    }

    protected void triggerInNewWave(String triggeredBy) {
        triggerInNewWave(triggeredBy, () -> nodeContext().triggerInNextWave());
    }

    protected final Closeable scheduleAndCancelOnClose(Duration delay, Runnable task) {
        Integer scheduleId = ++scheduleIdGenerator;
        Closeable schedule = runner.executor().schedule(delay, () -> {
            schedulesById.remove(scheduleId);
            task.run();
        });
        schedulesById.put(scheduleId, schedule);
        return new BaseIdempotentCloseable() {
            @Override
            protected void doClose() {
                asUnchecked(((AutoCloseable) () -> Closeable.closeSafelyIfNotNull(logger, schedulesById.remove(scheduleId)))::close);
            }

            @Override
            public String toString() {
                return schedule.toString();
            }
        };
    }

    @Override
    @OverridingMethodsMustInvokeSuper
    public void close() {
        if (!schedulesById.isEmpty()) {
            logger.debug("{}: closing {} pending scheduled tasks", name, schedulesById.size());
            schedulesById.values().forEach(closeable -> Closeable.closeSafelyIfNotNull(logger, closeable));
            schedulesById.clear();
        }
        super.close();
    }

    private void triggerInNewWave(String triggeredBy, BooleanSupplier trigger) {
        if (checkGraphClosedOnTrigger(triggeredBy)) {
            return;
        }
        runner.executor().execute(triggerTaskName, () -> {
            if (checkGraphClosedOnTrigger(triggeredBy)) {
                return;
            }
            boolean wasNotAlreadyTriggered = trigger.getAsBoolean();
            if (wasNotAlreadyTriggered) {
                runner.scheduleNewWave(name + ": " + triggeredBy);
            } else {
                logger.debug("{}: not triggering as node is already pending trigger, tiggeredBy was: {}", name, triggeredBy);
            }
        });
    }

    private boolean checkGraphClosedOnTrigger(String triggeredBy) {
        if (runner.graph().isClosedPlain()) {
            logger.debug("{}: Not triggering, graph closed, triggeredBy was: {}", name, triggeredBy);
            return true;
        } else {
            return false;
        }
    }
}