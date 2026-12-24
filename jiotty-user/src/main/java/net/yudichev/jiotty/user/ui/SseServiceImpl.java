package net.yudichev.jiotty.user.ui;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableListMultimap;
import com.google.inject.BindingAnnotation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.yudichev.jiotty.adminalerts.AdminAlertService;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.throttling.ThrottlingConsumer;
import net.yudichev.jiotty.common.observer.ObservableValue;
import net.yudichev.jiotty.common.observer.SimpleObservableValue;
import net.yudichev.jiotty.user.ui.options.Option;
import net.yudichev.jiotty.user.ui.options.OptionDto;
import net.yudichev.jiotty.user.ui.sse.SseChannel;
import net.yudichev.jiotty.user.ui.sse.SseChannel.SseSink;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static net.yudichev.jiotty.adminalerts.AdminAlertSeverity.ERROR;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.CompletableFutures.toFutureOfList;
import static net.yudichev.jiotty.user.ui.Bindings.UIExecutor;
import static net.yudichev.jiotty.user.ui.UIServerModule.Dependency;
import static net.yudichev.jiotty.user.ui.UIServerModule.SubjectId;

/// A service that streams one user's options and displayables to the user's open UI clients over the shared [SseChannel] transport, and counts the streams
/// that are open. The service's timers make visible a new client that waits a long time for its first image of the options and displayables.
public final class SseServiceImpl extends BaseLifecycleComponent implements SseService, OpenStreamCount {
    @VisibleForTesting
    static final String HEADERS_TO_SNAPSHOT_START_TIMER = "sse_headers_to_snapshot_start_seconds";
    @VisibleForTesting
    static final String DISPLAYABLES_SNAPSHOT_TIMER = "sse_displayables_snapshot_seconds";
    @VisibleForTesting
    static final String OPTIONS_SNAPSHOT_TIMER = "sse_options_snapshot_seconds";
    @VisibleForTesting
    static final String OPTIONS_UPDATE_EVENT = "options-update";
    @VisibleForTesting
    static final String DISPLAYABLE_UPDATE_EVENT = "displayable-update";

    private static final Logger logger = LogManager.getLogger(SseServiceImpl.class);
    private static final Pattern TAB_NAME_TO_ID_CONVERSION_PATTERN = Pattern.compile("[^A-Za-z0-9_-]");

    private final Provider<SchedulingExecutor> executorProvider;
    private final OptionRegistry optionRegistry;
    private final DisplayableRegistry displayableRegistry;
    private final SseChannel.Factory channelFactory;
    private final AdminAlertService alertService;
    private final Duration optionsThrottlingPeriod;
    private final String userId;
    private final int maxStreams;
    private final MeterRegistry meterRegistry;
    private final Timer headersToSnapshotStartTimer;
    private final Timer displayablesSnapshotTimer;
    private final Timer optionsSnapshotTimer;
    private final SimpleObservableValue<Integer> openStreamCountValue = ObservableValue.simple(0);

    private SchedulingExecutor executor;
    private SseChannel channel;
    private ThrottlingConsumer<Object> optionSnapshotThrottle;
    private Closeable optionRegistrySubscription;
    private Closeable displayableUpdateSubscription;
    private Closeable displayableRegistrationSubscription;

    @Inject
    public SseServiceImpl(@UIExecutor Provider<SchedulingExecutor> executorProvider,
                          OptionRegistry optionRegistry,
                          DisplayableRegistry displayableRegistry,
                          SseChannel.Factory channelFactory,
                          @Dependency AdminAlertService alertService,
                          @OptionsThrottlingPeriod Duration optionsThrottlingPeriod,
                          @SubjectId String userId,
                          @MaxStreams int maxStreams,
                          MeterRegistry meterRegistry) {
        this.executorProvider = checkNotNull(executorProvider, "executorProvider");
        this.optionRegistry = checkNotNull(optionRegistry, "optionRegistry");
        this.displayableRegistry = checkNotNull(displayableRegistry, "displayableRegistry");
        this.channelFactory = checkNotNull(channelFactory, "channelFactory");
        this.alertService = checkNotNull(alertService, "alertService");
        this.optionsThrottlingPeriod = checkNotNull(optionsThrottlingPeriod, "optionsThrottlingPeriod");
        this.userId = checkNotNull(userId, "userId");
        checkArgument(maxStreams > 0, "maxStreams must be positive: %s", maxStreams);
        this.maxStreams = maxStreams;
        this.meterRegistry = checkNotNull(meterRegistry, "meterRegistry");
        headersToSnapshotStartTimer = registerSnapshotTimer(HEADERS_TO_SNAPSHOT_START_TIMER);
        displayablesSnapshotTimer = registerSnapshotTimer(DISPLAYABLES_SNAPSHOT_TIMER);
        optionsSnapshotTimer = registerSnapshotTimer(OPTIONS_SNAPSHOT_TIMER);
    }

    @Override
    protected void doStart() {
        executor = executorProvider.get();
        // Named after the user, because the channel logs from container threads, whose names carry no subject.
        channel = channelFactory.create("ui-" + userId, executor, UIJson.WRITER, maxStreams);
        channel.start();
        optionSnapshotThrottle = new ThrottlingConsumer<>(executor,
                                                          optionsThrottlingPeriod,
                                                          _ -> ifStartedAndNotLifecycling(() -> sendOptionSnapshotTo(channel.broadcastSink())));
        optionRegistrySubscription = optionRegistry.subscribeToSnapshotChanges(() -> optionSnapshotThrottle.accept(null));
        displayableUpdateSubscription = displayableRegistry.subscribeToUpdates(displayable -> sendDisplayableUpdate(displayable, channel.broadcastSink()));
        displayableRegistrationSubscription =
                displayableRegistry.subscribeToRegistrations(displayable -> sendDisplayableUpdate(displayable, channel.broadcastSink()));
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger,
                             displayableRegistrationSubscription,
                             displayableUpdateSubscription,
                             optionRegistrySubscription,
                             optionSnapshotThrottle,
                             channel);
    }

    private Timer registerSnapshotTimer(String name) {
        return Timer.builder(name).publishPercentileHistogram().register(meterRegistry);
    }

    /// Delivers to `consumer` on the [UIExecutor] executor.
    @Override
    public Closeable subscribe(Consumer<Integer> consumer) {
        checkNotNull(consumer, "consumer");
        return whenStartedAndNotLifecycling(() -> openStreamCountValue.subscribe(executor, consumer));
    }

    @Override
    public Closeable startSse(HttpServletRequest request, HttpServletResponse response, Runnable onStreamClosed) {
        Timer.Sample headersToSnapshotStartSample = Timer.start(meterRegistry);
        // Read under the lifecycle lock in every state, because a stopped channel refuses the stream and releases its exchange.
        SseChannel streamChannel = whenNotLifecycling(() -> {
            checkState(channel != null, "%s was asked for a stream before it started", this);
            return channel;
        });
        var countedStream = new CountedStream();
        return streamChannel.startStream(request,
                                         response,
                                         () -> {
                                             onStreamClosed.run();
                                             ifNotStopped(countedStream::uncount);
                                         },
                                         sink -> {
                                             ifNotStopped(countedStream::count);
                                             sendInitialImageTo(sink, headersToSnapshotStartSample);
                                         });
    }

    private void sendInitialImageTo(SseSink sink, Timer.Sample headersToSnapshotStartSample) {
        ifStartedAndNotLifecycling(() -> {
            headersToSnapshotStartSample.stop(headersToSnapshotStartTimer);
            Timer.Sample displayablesSample = Timer.start(meterRegistry);
            Timer.Sample optionsSample = Timer.start(meterRegistry);
            sendDisplayablesSnapshotTo(sink).whenComplete((_, throwable) -> {
                if (throwable == null) {
                    displayablesSample.stop(displayablesSnapshotTimer);
                } else {
                    logger.debug("Displayables snapshot failed before completing the timer", throwable);
                }
            });
            sendOptionSnapshotTo(sink).whenComplete((_, throwable) -> {
                if (throwable == null) {
                    optionsSample.stop(optionsSnapshotTimer);
                } else {
                    logger.debug("Options snapshot failed before completing the timer", throwable);
                }
            });
        });
    }

    /// Runs `action` unless this service has stopped, deciding under the lifecycle lock. Teardown runs on a thread of its own. Teardown stops the registries
    /// that `action` reads immediately after this service. The lock is held across the read, so the decision holds until the read completes.
    private void ifStartedAndNotLifecycling(Runnable action) {
        whenNotLifecycling(() -> {
            if (isStartedPlain()) {
                action.run();
            }
        });
    }

    private CompletableFuture<?> sendOptionSnapshotTo(SseSink target) {
        return optionRegistry.all().stream()
                             .map(Option::toDto)
                             .collect(toFutureOfList())
                             .whenCompleteAsync((allOptionDtos, throwable) -> {
                                 if (throwable == null) {
                                     var optionsByTabNameBuilder = ImmutableListMultimap.<String, OptionDto>builderWithExpectedKeys(allOptionDtos.size());
                                     for (OptionDto optionDto : allOptionDtos) {
                                         optionsByTabNameBuilder.put(optionDto.tabName(), optionDto);
                                     }
                                     ImmutableListMultimap<String, OptionDto> optionsByTabName = optionsByTabNameBuilder.build();
                                     var tabsBuilder = ImmutableList.<OptionsTab>builderWithExpectedSize(optionsByTabName.keySet().size());
                                     optionsByTabName.asMap()
                                                     .forEach((tabName, tabDtos) -> tabsBuilder.add(new OptionsTab(toDomId(tabName), tabName, tabDtos)));
                                     target.send(OPTIONS_UPDATE_EVENT, new OptionsUpdateFrame(tabsBuilder.build()));
                                 } else {
                                     // A failure here is a defect in this server and leaves the user's options tab stale, so an operator receives an ERROR
                                     // admin alert.
                                     alertService.raise(ERROR, "Failed to generate options DTOs", logger, throwable);
                                 }
                             }, executor);
    }

    private CompletableFuture<Void> sendDisplayablesSnapshotTo(SseSink target) {
        Collection<Displayable> allDisplayables = displayableRegistry.all();
        var futures = new ArrayList<CompletableFuture<?>>(allDisplayables.size());
        for (Displayable displayable : allDisplayables) {
            futures.add(sendDisplayableUpdate(displayable, target));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }

    private CompletableFuture<?> sendDisplayableUpdate(Displayable displayable, SseSink target) {
        return displayable.toDto().whenCompleteAsync((displayableDto, throwable) -> {
            if (throwable != null) {
                alertService.raise(ERROR, "Displayable failed to generate its DTO", logger, displayable.getId(), throwable);
                return;
            }
            target.send(DISPLAYABLE_UPDATE_EVENT, displayable.getId(), new DisplayableUpdateFrame(displayable.getId(), displayableDto));
        }, executor);
    }

    private static String toDomId(String raw) {
        return TAB_NAME_TO_ID_CONVERSION_PATTERN.matcher(raw).replaceAll("-");
    }

    /// One stream's share of the open-stream count.
    private final class CountedStream {
        private boolean counted;

        public void count() {
            counted = true;
            changeOpenStreamCount(1);
        }

        /// Removes the stream from the count if [#count()] added the stream. [SseChannel] also runs the close callback for a stream that it refuses or that
        /// fails to open.
        public void uncount() {
            if (counted) {
                changeOpenStreamCount(-1);
            }
        }

        private void changeOpenStreamCount(int delta) {
            openStreamCountValue.accept(openStreamCountValue.get() + delta);
        }
    }

    private record OptionsUpdateFrame(List<OptionsTab> tabs) {}

    private record OptionsTab(String id, String name, Collection<OptionDto> options) {}

    private record DisplayableUpdateFrame(String id, DisplayableDto dto) {}

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface OptionsThrottlingPeriod {
    }

    /// The most clients the user's displayables stream accepts at once.
    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface MaxStreams {
    }
}
