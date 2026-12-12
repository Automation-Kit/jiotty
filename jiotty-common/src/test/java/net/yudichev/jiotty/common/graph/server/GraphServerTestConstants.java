package net.yudichev.jiotty.common.graph.server;

import java.time.Duration;

/// The package-private constants of this package, for tests in other packages and repos.
public final class GraphServerTestConstants {
    /// The first delay before [BaseGraphBasedServer] re-creates a panicked graph, before its randomisation of up to half either side.
    public static final Duration INITIAL_REINIT_DELAY = BaseGraphBasedServer.INITIAL_REINIT_DELAY;

    private GraphServerTestConstants() {
    }

    /// @return the reason that [BasePanicPassingGraphBasedServer] gives the owning application for a panic of the server named `serverName` that has no
    ///         message
    public static String defaultPanicReason(String serverName) {
        return BasePanicPassingGraphBasedServer.defaultPanicReason(serverName);
    }
}
