package net.yudichev.jiotty.appliance;

import net.yudichev.jiotty.common.lang.HasName;

import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;

public interface Appliance extends HasName {
    /// Tells whether a failure of a future that [#execute] returned reports a command that a newer command to the same appliance replaced.
    ///
    /// @return `true` if `failure` or any of its causes is a [CancellationException]
    static boolean isSuperseded(Throwable failure) {
        return findInCausalChain(failure, CancellationException.class).isPresent();
    }

    /// @return a future that completes when the appliance has carried out `command`. It fails with a [CancellationException], which [#isSuperseded]
    ///         detects, if a newer command to this appliance replaces `command` before `command` completes
    CompletableFuture<?> execute(Command<?> command);

    Set<CommandMeta<?>> getAllSupportedCommandMetadata();

    default CompletableFuture<?> turnOn() {
        return execute(PowerCommand.ON);
    }

    default CompletableFuture<?> turnOff() {
        return execute(PowerCommand.OFF);
    }
}
