package net.yudichev.jiotty.common.inject;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.SequentialOperationQueue;
import net.yudichev.jiotty.common.lang.MutableReference;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.supplyAsync;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BaseLifecycleComponentTest {
    private static final RuntimeException FAILURE = new RuntimeException("oops");
    private static final Duration MULTI_THREADED_TIMEOUT = Duration.ofSeconds(10);
    /// How long a call that must block is watched. A call that returns within the period fails the test.
    private static final Duration BLOCKED_CALL_OBSERVATION_PERIOD = Duration.ofMillis(200);

    private final List<String> actionsRun = new ArrayList<>();
    private final TestComponent component = new TestComponent();
    private final ProgrammableClock clock = new ProgrammableClock();
    private final SchedulingExecutor executor = clock.createSingleThreadedSchedulingExecutor("test");
    private final SequentialOperationQueue queue = new SequentialOperationQueue(executor);

    @Test
    void ifNotStoppedRunsTheActionWhileStarted() {
        component.start();

        component.guardedRun("while-started");

        assertThat(actionsRun).containsExactly("while-started");
    }

    /// A producer commonly delivers its current value synchronously when subscribed to, which happens on the starting thread inside
    /// [BaseLifecycleComponent#doStart()]. That value must reach the component, so the admitted window opens there.
    @Test
    void ifNotStoppedRunsTheActionDeliveredSynchronouslyDuringStart() {
        component.onStart = () -> component.guardedRun("during-start");

        component.start();

        assertThat(actionsRun).containsExactly("during-start");
    }

    @Test
    void ifNotStoppedSkipsTheActionBeforeStart() {
        component.guardedRun("before-start");

        assertThat(actionsRun).isEmpty();
    }

    @Test
    void ifNotStoppedSkipsTheActionAfterStop() {
        component.start();
        component.stop();

        component.guardedRun("after-stop");

        assertThat(actionsRun).isEmpty();
    }

    /// The shape the guard is written for: the check sits inside the submitted task rather than around the submission, so a stop landing between the two
    /// skips the work. Deciding at submission time would have admitted this task.
    @Test
    void ifNotStoppedSkipsATaskSubmittedBeforeTheStopThatRunsAfterIt() {
        component.start();

        executor.tryExecute("task", () -> {
            actionsRun.add("task-entered");
            component.guardedRun("submitted-before-stop");
        });
        component.stop();
        clock.tick();

        // Recording the entry proves the executor really ran the task, so the absent second entry is the guard's doing.
        assertThat(actionsRun).containsExactly("task-entered");
    }

    /// A callback that arrives while teardown is under way is turned away, because the executor it would submit to is torn down moments later.
    @Test
    void ifNotStoppedSkipsTheActionDuringStop() {
        component.onStop = () -> component.guardedRun("during-stop");
        component.start();

        component.stop();

        assertThat(actionsRun).isEmpty();
    }

    @Test
    void submitWhileStartedCompletesWithTheOperationsOutcome() {
        component.start();

        CompletableFuture<String> future = component.submitWhileStarted(queue::submit, () -> completedFuture("outcome"));
        clock.tick();

        assertThat(future).isCompletedWithValue("outcome");
    }

    @Test
    void submitWhileStartedQueuedBeforeTheStopNeverCompletesAndRunsNothing() {
        component.start();

        CompletableFuture<String> future = component.submitWhileStarted(queue::submit, () -> {
            actionsRun.add("operation");
            return completedFuture("outcome");
        });
        component.stop();
        clock.tick();

        assertThat(future).isNotDone();
        assertThat(actionsRun).isEmpty();
    }

    @Test
    void submitWhileStartedAfterTheStopNeverCompletesAndRunsNothing() {
        component.start();
        component.stop();

        CompletableFuture<String> future = component.submitWhileStarted(queue::submit, () -> {
            actionsRun.add("operation");
            return completedFuture("outcome");
        });
        clock.tick();

        assertThat(future).isNotDone();
        assertThat(actionsRun).isEmpty();
    }

    @Test
    void executeWhileStartedBeforeTheFirstStartNeverCompletesAndRunsNothing() {
        CompletableFuture<String> future = component.executeWhileStarted(() -> {
            actionsRun.add("operation");
            return completedFuture("outcome");
        });

        assertThat(future).isNotDone();
        assertThat(actionsRun).isEmpty();
    }

    @Test
    void executeWhileStartedRunsTheOperationOnTheCallingThread() {
        component.start();
        var operationThread = new MutableReference<Thread>();

        CompletableFuture<String> future = component.executeWhileStarted(() -> {
            operationThread.set(Thread.currentThread());
            return completedFuture("outcome");
        });

        assertThat(future).isCompletedWithValue("outcome");
        assertThat(operationThread.get()).isSameAs(Thread.currentThread());
    }

    @Test
    void executeWhileStartedDeliversAFailureWhileStarted() {
        component.start();
        var operation = new CompletableFuture<String>();
        CompletableFuture<String> future = component.executeWhileStarted(() -> operation);

        operation.completeExceptionally(FAILURE);

        assertThat(future).failsWithin(Duration.ZERO).withThrowableThat().withCause(FAILURE);
    }

    @Test
    void executeWhileStartedDeliversASuccessThatArrivesAfterTheStop() {
        component.start();
        var operation = new CompletableFuture<String>();
        CompletableFuture<String> future = component.executeWhileStarted(() -> operation);
        component.stop();

        operation.complete("outcome");

        assertThat(future).isCompletedWithValue("outcome");
    }

    @Test
    void executeWhileStartedNeverCompletesWhenTheOperationFailsAfterTheStop() {
        component.start();
        var operation = new CompletableFuture<String>();
        CompletableFuture<String> future = component.executeWhileStarted(() -> operation);
        component.stop();

        operation.completeExceptionally(FAILURE);

        assertThat(future).isNotDone();
    }

    @Test
    void submitWhileStartedRethrowsWhatTheSubmissionThrowsWhileStarted() {
        component.start();

        assertThatThrownBy(() -> component.submitWhileStarted(_ -> {throw FAILURE;}, () -> completedFuture("outcome"))).isSameAs(FAILURE);
    }

    /// The stop closes the executor to which the operation is being submitted, so the submission is rejected.
    @Test
    void submitWhileStartedNeverCompletesWhenTheSubmissionThrowsBecauseOfAStopUnderWay() {
        component.start();

        CompletableFuture<String> future = component.submitWhileStarted(_ -> {
            component.stop();
            throw FAILURE;
        }, () -> completedFuture("outcome"));

        assertThat(future).isNotDone();
    }

    /// A component's stop waits for the component's own threads to finish. A call from such a thread must return while the stop is still running.
    @Test
    void executeWhileStartedDuringTheStopReturnsWithoutWaitingForTheStopToFinish() {
        component.onStop = () -> assertThat(supplyAsync(() -> component.executeWhileStarted(() -> completedFuture("outcome"))))
                .succeedsWithin(MULTI_THREADED_TIMEOUT)
                .satisfies(future -> assertThat(future).isNotDone());
        component.start();

        component.stop();
    }

    @Test
    void executeWhileStartedDuringTheStartRunsTheOperationOnceTheStartFinishes() {
        var callerRunning = new CompletableFuture<Void>();
        var futureHolder = new MutableReference<CompletableFuture<CompletableFuture<String>>>();
        component.onStart = () -> {
            futureHolder.set(supplyAsync(() -> {
                callerRunning.complete(null);
                return component.executeWhileStarted(() -> completedFuture("outcome"));
            }));
            assertThat(callerRunning).succeedsWithin(MULTI_THREADED_TIMEOUT);
            assertThat(futureHolder.get()).as("a call made during the start")
                                          .failsWithin(BLOCKED_CALL_OBSERVATION_PERIOD)
                                          .withThrowableThat()
                                          .isInstanceOf(TimeoutException.class);
        };

        component.start();

        assertThat(futureHolder.get()).succeedsWithin(MULTI_THREADED_TIMEOUT).satisfies(future -> assertThat(future).isCompletedWithValue("outcome"));
    }

    @Test
    void executeWhileStartedAfterAFailedStartNeverCompletesAndRunsNothing() {
        component.onStart = () -> {throw FAILURE;};
        assertThatThrownBy(component::start).isSameAs(FAILURE);

        CompletableFuture<String> future = component.executeWhileStarted(() -> {
            actionsRun.add("operation");
            return completedFuture("outcome");
        });

        assertThat(future).isNotDone();
        assertThat(actionsRun).isEmpty();
    }

    private final class TestComponent extends BaseLifecycleComponent {
        private Runnable onStart = () -> {};
        private Runnable onStop = () -> {};

        void guardedRun(String actionName) {
            ifNotStopped(() -> actionsRun.add(actionName));
        }

        @Override
        protected void doStart() {
            onStart.run();
        }

        @Override
        protected void doStop() {
            onStop.run();
        }
    }
}
