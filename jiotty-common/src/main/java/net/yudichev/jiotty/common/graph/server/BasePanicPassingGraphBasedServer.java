package net.yudichev.jiotty.common.graph.server;

import com.google.common.annotations.VisibleForTesting;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.app.PanicHandler;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.graph.GraphMetrics;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.function.DoubleSupplier;

import static com.google.common.base.Preconditions.checkNotNull;

/// A [BaseGraphBasedServer] whose graph is too expensive to build again after each panic. A panic of the graph panics the application that owns this
/// server, and no graph is built again until this server stops.
public abstract class BasePanicPassingGraphBasedServer extends BaseGraphBasedServer {
    private final Logger logger = LogManager.getLogger(getClass());

    private final ApplicationLifecycleControl ownerLifecycleControl;

    /// @param meterRegistry         receives the [GraphMetrics] of this server's graphs. The `graph` tag of the timers is the simple name of this server's
    ///                              class.
    /// @param ownerLifecycleControl the control of the application that owns this server
    protected BasePanicPassingGraphBasedServer(Provider<SchedulingExecutor> executorProvider,
                                               CurrentDateTimeProvider timeProvider,
                                               DoubleSupplier backoffRng,
                                               MeterRegistry meterRegistry,
                                               ApplicationLifecycleControl ownerLifecycleControl) {
        super(executorProvider, timeProvider, backoffRng, meterRegistry);
        this.ownerLifecycleControl = checkNotNull(ownerLifecycleControl);
    }

    /// @return the reason that [#handlePanic] gives the owning application for a panic of the server named `serverName` that has no message
    @VisibleForTesting
    static String defaultPanicReason(String serverName) {
        return serverName + " panicked";
    }

    /// Panics the owning application with `message`, or, when `message` is `null`, with this server's [name][#name()] followed by ` panicked`. The
    /// application's [PanicHandler] receives `cause`, or an exception that carries the reason when `cause` is `null`.
    ///
    /// @implSpec An override must clear what it holds of the closed graph, then must return `super.handlePanic(message, cause)`, which panics the owning
    ///           application.
    @Override
    protected boolean handlePanic(@Nullable String message, @Nullable Throwable cause) {
        logger.info("Passing the panic up: {}", panicReason);
        String reason = message == null ? defaultPanicReason(name()) : message;
        ownerLifecycleControl.panic(reason, cause == null ? new RuntimeException(reason) : cause);
        return false;
    }
}
