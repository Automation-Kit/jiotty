package net.yudichev.jiotty.connector.slide;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

/// A controller of one motorised curtain slide. A future that a method of the service returns never completes if the service is not started.
public interface SlideService {
    CompletableFuture<SlideInfo> getSlideInfo(Executor executor);

    default CompletableFuture<SlideInfo> getSlideInfo() {
        return getSlideInfo(directExecutor()); // because OkHttp calls are async
    }

    CompletableFuture<Void> setSlidePosition(double position, Executor executor);

    default CompletableFuture<Void> setSlidePosition(double position) {
        return setSlidePosition(position, directExecutor());  // because OkHttp calls are async
    }

    default CompletableFuture<Void> openSlide(Executor executor) {
        return setSlidePosition(0, executor);
    }

    default CompletableFuture<Void> openSlide() {
        return openSlide(directExecutor()); // because OkHttp calls are async
    }

    default CompletableFuture<Void> closeSlide(Executor executor) {
        return setSlidePosition(1, executor);
    }

    default CompletableFuture<Void> closeSlide() {
        return closeSlide(directExecutor()); // because OkHttp calls are async
    }
}
