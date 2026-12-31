package net.yudichev.jiotty.common.graph;

import net.yudichev.jiotty.common.lang.Closeable;

public interface Node extends Closeable {
    void initialise(NodeContext nodeContext);

    /// Updates this node's state. The graph calls this method in these waves:
    /// - the first wave after [Graph#registerNode], whether or not a parent has changed;
    /// - each wave in which a parent reports a change;
    /// - each wave that follows a call of [NodeContext#triggerInNextWave()] or [NodeContext#triggerMeAndParentsInNextWave()] for this node.
    ///
    /// @return `true` if any value that this node's children can read has changed, in which case the graph calls this method on the children in the same wave
    boolean wave();

    default void afterWave() {
    }

    @Override
    default void close() {
    }
}
