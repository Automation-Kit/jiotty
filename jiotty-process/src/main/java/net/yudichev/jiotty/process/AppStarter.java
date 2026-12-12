package net.yudichev.jiotty.process;

import com.google.common.annotations.VisibleForTesting;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import net.yudichev.jiotty.common.app.Application;
import net.yudichev.jiotty.common.lang.MutableReference;
import net.yudichev.jiotty.process.Bindings.ProcessApplication;
import org.apache.logging.log4j.LogManager;

import java.nio.file.Path;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.inject.SpecifiedAnnotation.forAnnotation;

@SuppressWarnings({"UseOfSystemOutOrSystemErr", "JavaPrintToLogpoint"}) // the process reports Log4j's own shutdown on stdout, outliving every logger
public final class AppStarter {
    /// The exit status of a process that stopped on a panic, so that a supervisor restarting only failed processes restarts it.
    @VisibleForTesting
    static final int PANIC_EXIT_STATUS = 70;

    /// Runs the process until it stops. A panic stops it with a non-zero exit status, for its supervisor to restart it.
    public static void start(Supplier<InitModule> initModuleSupplier) {
        start(initModuleSupplier, PanicRecord.NONE, PanicReporter.NONE);
    }

    /// As [#start(Supplier)], keeping the reason for a panic in `panicRecordFile` so that the restarted process can read it back from the [PanicRecord] bound
    /// in its root injector.
    public static void start(Supplier<InitModule> initModuleSupplier, Path panicRecordFile) {
        start(initModuleSupplier, new FilePanicRecord(panicRecordFile), PanicReporter.NONE);
    }

    /// Runs the process until it stops. A panic stops it with a non-zero exit status, for its supervisor to restart it, after `panicReporter` has been
    /// given the panic's reason and cause.
    public static void start(Supplier<InitModule> initModuleSupplier, PanicReporter panicReporter) {
        start(initModuleSupplier, PanicRecord.NONE, panicReporter);
    }

    private static void start(Supplier<InitModule> initModuleSupplier, PanicRecord panicRecord, PanicReporter panicReporter) {
        start(initModuleSupplier, panicRecord, panicReporter, AppStarter::shutDownLogging, System::exit);
    }

    /// @param loggingShutdown runs once the application has stopped, whatever stopped it
    /// @param exitAction      given the process's exit status once the application has stopped on a panic
    @VisibleForTesting
    static void start(Supplier<? extends Module> initModuleSupplier,
                      PanicRecord panicRecord,
                      PanicReporter panicReporter,
                      Runnable loggingShutdown,
                      IntConsumer exitAction) {
        // Set on the panicking thread before the panic requests the shutdown, and read here once after run() returns, which that request orders after it. A
        // panic whose handler runs after another request has already ended the run goes unrecorded, the shutdown having been asked for regardless.
        var panic = new MutableReference<Panic>();
        Panic recordedPanic;
        try {
            Application.builder()
                       .setName("init")
                       .addModule(initModuleSupplier)
                       .addModule(() -> new AbstractModule() {
                           @Override
                           protected void configure() {
                               bind(PanicRecord.class).toInstance(panicRecord);
                           }
                       })
                       .withAnnotation(forAnnotation(ProcessApplication.class))
                       .withPanicHandler((reason, cause) -> panic.set(new Panic(reason, cause)))
                       .build()
                       .run();
            recordedPanic = panic.get();
            if (recordedPanic != null) {
                panicRecord.write(recordedPanic.reason());
                panicReporter.report(recordedPanic.reason(), recordedPanic.cause());
            }
        } finally {
            loggingShutdown.run();
        }
        if (recordedPanic != null) {
            exitAction.accept(PANIC_EXIT_STATUS);
        }
    }

    private static void shutDownLogging() {
        System.out.println("Shutting down Log4j...");
        LogManager.shutdown();
        System.out.println("... log4j shut down");
    }

    private record Panic(String reason, Throwable cause) {
        Panic {
            checkNotNull(reason);
            checkNotNull(cause);
        }
    }
}
