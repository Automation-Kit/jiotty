package net.yudichev.jiotty.process;

import com.google.inject.AbstractModule;
import com.google.inject.Module;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.process.Bindings.ProcessApplication;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static org.assertj.core.api.Assertions.assertThat;

class AppStarterTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final CompletableFuture<ApplicationLifecycleControl> processControl = new CompletableFuture<>();
    private final CompletableFuture<PanicRecord> boundPanicRecord = new CompletableFuture<>();
    private final CompletableFuture<Void> loggingShutdownSignal = new CompletableFuture<>();
    private final CompletableFuture<Integer> exitStatus = new CompletableFuture<>();
    /// Whether logging had been shut down by the time the exit status was given.
    private final CompletableFuture<Boolean> loggingShutDownBeforeExit = new CompletableFuture<>();
    private final CompletableFuture<ReportedPanic> reportedPanic = new CompletableFuture<>();
    @TempDir
    private Path tempDir;
    private FilePanicRecord panicRecord;
    private @Nullable Thread processThread;

    @BeforeEach
    void setUp() {
        panicRecord = new FilePanicRecord(tempDir.resolve("panic-reason"));
    }

    @AfterEach
    void tearDown() {
        if (processThread != null && processThread.isAlive()) {
            processControl.getNow(ApplicationLifecycleControl.NOOP).initiateShutdown();
            awaitProcessEnd();
        }
    }

    @Test
    void aPanicIsRecordedAndStopsTheProcessWithThePanicStatus() {
        startProcess();
        ApplicationLifecycleControl lifecycleControl = awaitProcessStart();

        lifecycleControl.panic("executor UserManagement has a full queue", new RuntimeException("full"));

        awaitProcessEnd();
        assertThat(exitStatus).succeedsWithin(TIMEOUT).isEqualTo(AppStarter.PANIC_EXIT_STATUS);
        assertThat(loggingShutDownBeforeExit).succeedsWithin(TIMEOUT).isEqualTo(true);
        assertThat(panicRecord.read()).contains("executor UserManagement has a full queue");
    }

    @Test
    void aPanicIsReportedWithItsCause_beforeLoggingShutsDown() {
        startProcess();
        var cause = new RuntimeException("full");

        awaitProcessStart().panic("executor UserManagement has a full queue", cause);

        awaitProcessEnd();
        assertThat(reportedPanic).succeedsWithin(TIMEOUT)
                                 .isEqualTo(new ReportedPanic("executor UserManagement has a full queue", cause, false));
    }

    @Test
    void aShutdownStopsTheProcessWithoutAnExitStatusARecordOrAReport() {
        startProcess();

        awaitProcessStart().initiateShutdown();

        awaitProcessEnd();
        assertThat(loggingShutdownSignal).isCompleted();
        assertThat(exitStatus).isNotDone();
        assertThat(panicRecord.read()).isEmpty();
        assertThat(reportedPanic).isNotDone();
    }

    @Test
    void theInitModuleIsGivenThePanicRecord() {
        startProcess();
        awaitProcessStart();

        assertThat(boundPanicRecord).succeedsWithin(TIMEOUT).isSameAs(panicRecord);
    }

    /// Runs the process on its own thread over a module that hands this test the process's lifecycle control and the bound [PanicRecord].
    private void startProcess() {
        Module initModule = capturingModule();
        PanicReporter panicReporter = (reason, cause) -> reportedPanic.complete(new ReportedPanic(reason, cause, loggingShutdownSignal.isDone()));
        IntConsumer exitAction = status -> {
            loggingShutDownBeforeExit.complete(loggingShutdownSignal.isDone());
            exitStatus.complete(status);
        };
        var thread = new Thread(() -> AppStarter.start(() -> initModule,
                                                       panicRecord,
                                                       panicReporter,
                                                       () -> loggingShutdownSignal.complete(null),
                                                       exitAction),
                                "process");
        processThread = thread;
        thread.start();
    }

    private Module capturingModule() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                requestInjection(new Object() {
                    @Inject
                    void capture(@ProcessApplication ApplicationLifecycleControl lifecycleControl, PanicRecord panicRecord) {
                        processControl.complete(lifecycleControl);
                        boundPanicRecord.complete(panicRecord);
                    }
                });
            }
        };
    }

    private ApplicationLifecycleControl awaitProcessStart() {
        assertThat(processControl).succeedsWithin(TIMEOUT);
        return processControl.getNow(null);
    }

    private void awaitProcessEnd() {
        Thread thread = processThread;
        assert thread != null : "the process has not been started";
        asUnchecked(() -> thread.join(TIMEOUT));
        assertThat(thread.isAlive()).as("the process stopped").isFalse();
    }

    /// @param reason          the reason with which the panic was reported
    /// @param cause           the cause with which the panic was reported
    /// @param loggingShutDown `true` if logging had been shut down by the time the panic was reported
    private record ReportedPanic(String reason, Throwable cause, boolean loggingShutDown) {
        ReportedPanic {
            checkNotNull(reason);
            checkNotNull(cause);
        }
    }
}
