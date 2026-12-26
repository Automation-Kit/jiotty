package net.yudichev.jiotty.connector.slide;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static net.yudichev.jiotty.common.lang.CompletableFutures.completedFuture;
import static net.yudichev.jiotty.common.lang.CompletableFutures.failure;
import static net.yudichev.jiotty.connector.slide.VerifyingSlideService.POSITION_POLL_PERIOD;
import static net.yudichev.jiotty.connector.slide.VerifyingSlideService.POSITION_VERIFY_TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VerifyingSlideServiceTest {
    private static final String DEVICE_HOST = "192.0.2.1";

    private ProgrammableClock clock;
    @Mock
    private SlideService delegate;
    private VerifyingSlideService service;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock().withMdc();
        service = new VerifyingSlideService(delegate, DEVICE_HOST, clock, 0.11, clock);
        service.start();
    }

    @Test
    void getSlideInfo_completesWithTheSlideInfoReadOnTheGivenExecutor() {
        Executor executor = Runnable::run;
        var slideInfo = SlideInfo.of(0.4);
        when(delegate.getSlideInfo(executor)).thenReturn(CompletableFuture.completedFuture(slideInfo));

        assertThat(service.getSlideInfo(executor)).succeedsWithin(Duration.ZERO).isEqualTo(slideInfo);
    }

    @Test
    void oppositeCommandsInQuickSuccessionExecuteTheLastCommandAndCancelTheFirst() {
        when(delegate.getSlideInfo())
                .thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0))) // before moving towards 1.0
                .thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.05))); // moved back towards 0.0
        // these complete immediately in real life
        when(delegate.setSlidePosition(eq(1.0), any())).thenReturn(completedFuture());
        when(delegate.setSlidePosition(eq(0.0), any())).thenReturn(completedFuture());

        CompletableFuture<Void> setTo1Future = service.setSlidePosition(1.0);
        clock.tick();
        CompletableFuture<Void> setTo0Future = service.setSlidePosition(0.0);
        clock.tick();

        var inOrder = inOrder(delegate);
        inOrder.verify(delegate).setSlidePosition(eq(1.0), any());
        inOrder.verify(delegate).setSlidePosition(eq(0.0), any());

        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(setTo1Future).failsWithin(Duration.ZERO).withThrowableThat().havingCause().isInstanceOf(CancellationException.class);
        assertThat(setTo0Future).succeedsWithin(Duration.ZERO);
        verify(delegate, times(2)).getSlideInfo();
    }

    @Test
    void secondCommandWhileFirstIsStillGettingSlideInfoCancelsTheFirstAndMovesTheSlideToTheSecondPositionOnly() {
        var firstSlideInfo = new CompletableFuture<SlideInfo>();
        when(delegate.getSlideInfo()).thenReturn(firstSlideInfo);
        when(delegate.setSlidePosition(eq(0.0), any())).thenReturn(new CompletableFuture<>());

        CompletableFuture<Void> firstFuture = service.setSlidePosition(1.0);
        clock.tick();
        service.setSlidePosition(0.0);
        clock.tick();
        firstSlideInfo.complete(SlideInfo.of(0.0));
        clock.tick();

        assertThat(firstFuture).failsWithin(Duration.ZERO).withThrowableThat().havingCause().isInstanceOf(CancellationException.class);
        verify(delegate).setSlidePosition(eq(0.0), any());
        verify(delegate, never()).setSlidePosition(eq(1.0), any());
    }

    @Test
    void failedCommandFailsItsFutureAndTheNextCommandChecksThePositionFirst() {
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(1.0)));
        when(delegate.setSlidePosition(eq(0.0), any())).thenReturn(failure(new RuntimeException("slide unreachable")))
                                                       .thenReturn(completedFuture());

        CompletableFuture<Void> failedFuture = service.setSlidePosition(0.0);
        clock.tick();

        assertThat(failedFuture).failsWithin(Duration.ZERO).withThrowableThat().havingRootCause().withMessage("slide unreachable");

        service.setSlidePosition(0.0);
        clock.tick();

        verify(delegate, times(2)).getSlideInfo();
    }

    @Test
    void slideAlreadyWithinToleranceIsNotMoved() {
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.95)));

        CompletableFuture<Void> future = service.setSlidePosition(1.0);
        clock.tick();
        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(future).succeedsWithin(Duration.ZERO);
        verify(delegate, never()).setSlidePosition(anyDouble(), any());
    }

    @Test
    void failedPositionPollFailsTheMove() {
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0)))
                                     .thenReturn(failure(new RuntimeException("slide unreachable")));
        when(delegate.setSlidePosition(eq(1.0), any())).thenReturn(completedFuture());

        CompletableFuture<Void> future = service.setSlidePosition(1.0);
        clock.tick();
        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(future).failsWithin(Duration.ZERO)
                          .withThrowableThat()
                          .havingCause()
                          .withMessage("Failed to verify position of slide " + DEVICE_HOST + ": status poll failed");
    }

    @Test
    void moveStillOutsideTheToleranceAfterTheVerifyTimeoutFails() {
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0)));
        when(delegate.setSlidePosition(eq(1.0), any())).thenReturn(completedFuture());

        CompletableFuture<Void> future = service.setSlidePosition(1.0);
        clock.tick();
        clock.advanceTimeAndTick(POSITION_VERIFY_TIMEOUT);

        assertThat(future).isNotDone();

        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(future).failsWithin(Duration.ZERO)
                          .withThrowableThat()
                          .havingCause()
                          .withMessageStartingWith("Timed out verifying position of slide " + DEVICE_HOST + " after");
    }

    @Test
    void supersededMoveStopsPollingWhenItsInFlightPollCompletes() {
        var firstMovePoll = new CompletableFuture<SlideInfo>();
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0)))
                                     .thenReturn(firstMovePoll)
                                     .thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0)));
        when(delegate.setSlidePosition(anyDouble(), any())).thenReturn(completedFuture());

        service.setSlidePosition(1.0);
        clock.tick();
        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);
        CompletableFuture<Void> secondFuture = service.setSlidePosition(0.0);
        clock.tick();
        firstMovePoll.complete(SlideInfo.of(0.5));
        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(secondFuture).succeedsWithin(Duration.ZERO);
        verify(delegate, times(3)).getSlideInfo();
    }

    @Test
    void setSlidePositionAfterStop_returnsAFutureThatNeverCompletes() {
        service.stop();

        CompletableFuture<Void> future = service.setSlidePosition(1.0);
        clock.tick();

        assertThat(future).isNotDone();
        verifyNoInteractions(delegate);
    }

    @Test
    void stopWhileTheSlideMoves_endsThePollingAndTheFutureNeverCompletes() {
        when(delegate.getSlideInfo()).thenReturn(CompletableFuture.completedFuture(SlideInfo.of(0.0)));
        when(delegate.setSlidePosition(eq(1.0), any())).thenReturn(completedFuture());
        CompletableFuture<Void> future = service.setSlidePosition(1.0);
        clock.tick();

        service.stop();
        clock.advanceTimeAndTick(POSITION_POLL_PERIOD);

        assertThat(future).isNotDone();
        verify(delegate).getSlideInfo();
    }
}
