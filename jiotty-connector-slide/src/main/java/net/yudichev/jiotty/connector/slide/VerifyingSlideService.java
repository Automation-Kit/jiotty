package net.yudichev.jiotty.connector.slide;

import com.google.common.annotations.VisibleForTesting;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.connector.slide.SlideServiceModule.DeviceHost;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.function.Function.identity;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.CompletableFutures.completedFuture;

final class VerifyingSlideService extends BaseLifecycleComponent implements SlideService {
    private static final Logger logger = LogManager.getLogger(VerifyingSlideService.class);

    @VisibleForTesting
    static final Duration POSITION_POLL_PERIOD = Duration.ofSeconds(1);
    @VisibleForTesting
    static final Duration POSITION_VERIFY_TIMEOUT = Duration.ofSeconds(30);

    private final SlideService delegate;
    private final String deviceHost;
    private final ExecutorFactory executorFactory;
    private final double positionTolerance;
    private final CurrentDateTimeProvider currentDateTimeProvider;
    /// `null` until the first move.
    private @Nullable TargetPosition latestTargetPosition;
    private SchedulingExecutor executor;

    @Inject
    public VerifyingSlideService(@Delegate SlideService delegate,
                                 @DeviceHost String deviceHost,
                                 ExecutorFactory executorFactory,
                                 @Tolerance double positionTolerance,
                                 CurrentDateTimeProvider currentDateTimeProvider) {
        this.delegate = checkNotNull(delegate);
        this.deviceHost = checkNotNull(deviceHost);
        this.executorFactory = checkNotNull(executorFactory);
        this.positionTolerance = positionTolerance;
        this.currentDateTimeProvider = checkNotNull(currentDateTimeProvider);
    }

    @Override
    protected void doStart() {
        executor = executorFactory.createSingleThreadedSchedulingExecutor("slide-service");
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, executor);
    }

    @Override
    public CompletableFuture<SlideInfo> getSlideInfo(Executor executor) {
        return delegate.getSlideInfo(executor);
    }

    @Override
    public CompletableFuture<Void> setSlidePosition(double position, Executor executor) {
        return submitWhileStarted(operation -> this.executor.submit(operation::get).thenCompose(identity()),
                                  () -> move(position, executor));
    }

    // executor: the one the caller passed to setSlidePosition, which the delegate's move command completes on
    private CompletableFuture<Void> move(double position, Executor executor) {
        var targetPosition = new TargetPosition(position);
        TargetPosition previousPosition = latestTargetPosition;
        latestTargetPosition = targetPosition;
        boolean wasStillMoving = previousPosition != null && previousPosition.supersede(position);
        CompletableFuture<Void> command;
        if (wasStillMoving) {
            logger.debug("[{}] was moving, force new position {}", deviceHost, position);
            command = delegate.setSlidePosition(position, executor);
        } else {
            command = delegate.getSlideInfo()
                              .thenComposeAsync(slideInfo -> {
                                  if (targetPosition.isSuperseded()) {
                                      return completedFuture();
                                  }
                                  double currentPosition = slideInfo.position();
                                  boolean withinTolerance = withinTolerance(currentPosition, position);
                                  logger.debug("[{}] current position {}, target position {}, within tolerance of {}: {}",
                                               deviceHost, currentPosition, position, positionTolerance, withinTolerance);
                                  return withinTolerance ? completedFuture() : delegate.setSlidePosition(position, executor);
                              }, this.executor);
        }
        return targetPosition.awaitAfter(command);
    }

    private boolean withinTolerance(double currentPosition, double targetPosition) {
        return Math.abs(currentPosition - targetPosition) < positionTolerance;
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Delegate {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Tolerance {
    }

    private final class TargetPosition {
        private final double targetPosition;
        private final Instant deadline;
        private final CompletableFuture<Void> result = new CompletableFuture<>();
        /// The scheduled position poll, `null` until the first poll is scheduled.
        private @Nullable Closeable schedule;

        private TargetPosition(double targetPosition) {
            this.targetPosition = targetPosition;
            deadline = currentDateTimeProvider.currentInstant().plus(POSITION_VERIFY_TIMEOUT);
            logger.debug("[{}] deadline to reach position {} is {}", deviceHost, targetPosition, deadline);
        }

        /// Polls the slide's position once `command` succeeds.
        ///
        /// @return a future that completes when the slide reaches the target position. The future completes exceptionally when any of these happens first:
        /// - `command` fails;
        /// - a poll of the slide's position fails;
        /// - a poll later than [VerifyingSlideService#POSITION_VERIFY_TIMEOUT] after this target's creation finds the slide outside the tolerance;
        /// - a newer target [supersedes][#supersede(double)] this target.
        CompletableFuture<Void> awaitAfter(CompletableFuture<Void> command) {
            command.whenComplete((_, e) -> executor.tryExecute("slide command completed", () -> ifNotStopped(() -> {
                if (e == null) {
                    schedulePoll();
                } else {
                    result.completeExceptionally(e);
                }
            })));
            return result;
        }

        /// Fails this target's future with a [CancellationException] and cancels the scheduled position poll.
        ///
        /// @return `true` if this target's future was pending, in which case the slide may be moving towards this target's position
        boolean supersede(double newTargetPosition) {
            closeIfNotNull(schedule);
            return result.completeExceptionally(new CancellationException(
                    "Slide " + deviceHost + ": move to " + targetPosition + " superseded by a move to " + newTargetPosition));
        }

        boolean isSuperseded() {
            return latestTargetPosition != this;
        }

        private void schedulePoll() {
            if (isSuperseded()) {
                return;
            }
            logger.debug("[{}] will poll for position in {}", deviceHost, POSITION_POLL_PERIOD);
            schedule = executor.schedule(POSITION_POLL_PERIOD, this::pollPosition);
        }

        private void pollPosition() {
            delegate.getSlideInfo()
                    .whenComplete((slideInfo, e) -> executor.tryExecute("slide position polled", () -> ifNotStopped(() -> {
                        if (isSuperseded()) {
                            return;
                        }
                        if (e == null) {
                            onPositionPolled(slideInfo.position());
                        } else {
                            result.completeExceptionally(new RuntimeException("Failed to verify position of slide " + deviceHost + ": status poll failed", e));
                        }
                    })));
        }

        private void onPositionPolled(double currentPosition) {
            logger.debug("[{}] current pos {}, target pos {}", deviceHost, currentPosition, targetPosition);
            if (withinTolerance(currentPosition, targetPosition)) {
                logger.debug("[{}] reached satisfiable position", deviceHost);
                result.complete(null);
            } else if (currentDateTimeProvider.currentInstant().isAfter(deadline)) {
                result.completeExceptionally(new RuntimeException(
                        "Timed out verifying position of slide " + deviceHost + " after " + POSITION_VERIFY_TIMEOUT + "+, target position " +
                        targetPosition + ", current position " + currentPosition));
            } else {
                schedulePoll();
            }
        }
    }
}
