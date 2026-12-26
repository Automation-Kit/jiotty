package net.yudichev.jiotty.connector.slide;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;

@ExtendWith(MockitoExtension.class)
class SlideServiceTest {
    private static final Executor CALLER_EXECUTOR = Runnable::run;

    @Mock(answer = CALLS_REAL_METHODS)
    private SlideService slideService;

    @Test
    void getSlideInfo_withoutAnExecutor_usesTheDirectExecutor() {
        var slideInfoFuture = new CompletableFuture<SlideInfo>();
        doReturn(slideInfoFuture).when(slideService).getSlideInfo(directExecutor());

        assertThat(slideService.getSlideInfo()).isSameAs(slideInfoFuture);
    }

    @ParameterizedTest
    @MethodSource
    void openAndClose_setTheEndPosition(Function<SlideService, CompletableFuture<Void>> operation, double expectedPosition, Executor expectedExecutor) {
        var positionFuture = new CompletableFuture<Void>();
        doReturn(positionFuture).when(slideService).setSlidePosition(expectedPosition, expectedExecutor);

        assertThat(operation.apply(slideService)).isSameAs(positionFuture);
    }

    static Stream<Arguments> openAndClose_setTheEndPosition() {
        return Stream.of(
                endPosition("openSlide(executor)", service -> service.openSlide(CALLER_EXECUTOR), 0.0, CALLER_EXECUTOR),
                endPosition("openSlide()", SlideService::openSlide, 0.0, directExecutor()),
                endPosition("closeSlide(executor)", service -> service.closeSlide(CALLER_EXECUTOR), 1.0, CALLER_EXECUTOR),
                endPosition("closeSlide()", SlideService::closeSlide, 1.0, directExecutor()));
    }

    private static Arguments endPosition(String name, Function<SlideService, CompletableFuture<Void>> operation, double position, Executor executor) {
        return argumentSet(name, operation, position, executor);
    }
}
