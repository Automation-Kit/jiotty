package net.yudichev.jiotty.connector.shelly;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.backoff.RetryableOperationExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.common.lang.Locks.inLock;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.connector.shelly.ShellyPlugImpl.SampleAggregator.MAX_SAMPLE_COUNT;

/// A [ShellyPlug] controlled through the [Switch component](https://shelly-api-docs.shelly.cloud/gen2/ComponentsAndServices/Switch) of the Shelly Gen2
/// device API.
public class ShellyPlugImpl extends BaseLifecycleComponent implements ShellyPlug {
    @VisibleForTesting
    static final String HTTP_SERVICE = "shelly";
    /// The time between the starts of two consecutive requests of a consumption measurement.
    @VisibleForTesting
    static final Duration SAMPLING_PERIOD = Duration.ofMinutes(1);

    private static final Logger logger = LogManager.getLogger(ShellyPlugImpl.class);

    private final String host;
    private final ExecutorFactory executorFactory;
    private final RetryableOperationExecutor retryableOperationExecutor;
    private final Request requestPowerOn;
    private final Request requestPowerOff;
    private final Request requestGetStatus;
    private final CurrentDateTimeProvider timeProvider;
    private final HttpClientFactory httpClientFactory;
    private OkHttpClient httpClient;

    private SchedulingExecutor executor;

    /// `null` until the first measurement starts.
    private @Nullable ConsumptionMeasurementImpl latestMeasurement;

    @Inject
    public ShellyPlugImpl(@Host String host,
                          ExecutorFactory executorFactory,
                          @Dependency RetryableOperationExecutor retryableOperationExecutor,
                          CurrentDateTimeProvider timeProvider,
                          HttpClientFactory httpClientFactory) {
        this.host = checkNotNull(host);
        this.executorFactory = checkNotNull(executorFactory);
        this.retryableOperationExecutor = checkNotNull(retryableOperationExecutor);
        this.timeProvider = checkNotNull(timeProvider);
        this.httpClientFactory = checkNotNull(httpClientFactory);
        String baseUrl = "http://" + host;
        requestPowerOn = new Request.Builder().url(baseUrl + "/rpc/Switch.Set?id=0&on=true").get().build();
        requestPowerOff = new Request.Builder().url(baseUrl + "/rpc/Switch.Set?id=0&on=false").get().build();
        requestGetStatus = new Request.Builder().url(baseUrl + "/rpc/Switch.GetStatus?id=0").get().build();
    }

    @Override
    protected void doStart() {
        executor = executorFactory.createSingleThreadedSchedulingExecutor("ShellyPlug-" + host);
        httpClient = createHttpClient();
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdown(httpClient), executor);
    }

    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(HTTP_SERVICE);
    }

    @Override
    public CompletableFuture<Boolean> powerOn() {
        return switchSet(requestPowerOn, "On");
    }

    @Override
    public CompletableFuture<Boolean> powerOff() {
        return switchSet(requestPowerOff, "Off");
    }

    @Override
    public CompletableFuture<SwitchStatus> getStatus() {
        return submitWhileStarted(operation -> retryableOperationExecutor.withBackOffAndRetry("Shelly-Switch.GetStatus-" + host, operation),
                                  () -> call(httpClient.newCall(requestGetStatus), SwitchStatus.class, 0));
    }

    private CompletableFuture<Boolean> switchSet(Request request, String targetStateName) {
        return submitWhileStarted(operation -> retryableOperationExecutor.withBackOffAndRetry("Shelly-Switch.Set" + targetStateName + "-" + host, operation),
                                  () -> call(httpClient.newCall(request), SwitchSetResponse.class, 0))
                .thenApply(SwitchSetResponse::wasOn);
    }

    @Override
    public ConsumptionMeasurement startMeasuringConsumption(Consumer<String> errorHandler) {
        return whenStartedAndNotLifecycling(() -> {
            checkState(latestMeasurement == null || !latestMeasurement.isRunning(), "Already started measuring consumption");
            return latestMeasurement = new ConsumptionMeasurementImpl(errorHandler);
        });
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Host {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }

    private class ConsumptionMeasurementImpl implements ConsumptionMeasurement {

        private final Consumer<String> errorHandler;

        // Approved concurrency: snap(), stop() and startMeasuringConsumption() run on the caller's thread, while the plug's executor adds samples;
        // approved by the user.
        private final Lock lock = new ReentrantLock();
        /// `null` means we are stopped
        private @Nullable SampleAggregator sampleAggregator = new SampleAggregator();
        private @Nullable Closeable nextSamplingSchedule;

        public ConsumptionMeasurementImpl(Consumer<String> errorHandler) {
            this.errorHandler = checkNotNull(errorHandler);
            logger.info("[{}] Starting sampling consumption", host);
            executor.execute("sampleConsumption", this::sample);
        }

        @Override
        public Optional<ConsumptionCurve> snap() {
            return inLock(lock, () -> {
                checkState(sampleAggregator != null, "Consumption sampling already stopped or failed earlier");
                return sampleAggregator.generateConsumptionCurve();
            });
        }

        @Override
        public Optional<ConsumptionCurve> stop() {
            return inLock(lock, () -> {
                var result = snap();
                logger.info("[{}] Stopping consumption sampling", host);
                stopAndReleaseResources();
                return result;
            });
        }

        private void sample() {
            Instant startTime = timeProvider.currentInstant();
            getStatus().whenComplete((switchStatus, e) -> executor.tryExecute(
                    "processConsumptionSample",
                    () -> ifNotStopped(() -> processResponse(startTime, switchStatus, e))));
        }

        /// @param switchStatus the status received, or `null` if the request failed
        /// @param e            the failure of the request, or `null` if the request succeeded
        private void processResponse(Instant sampleStartTime, @Nullable SwitchStatus switchStatus, @Nullable Throwable e) {
            logger.debug("[{}] Processing response {}", host, switchStatus);
            String errorMessage = inLock(lock, () -> {
                if (sampleAggregator == null) {
                    logger.debug("[{}] Discarded response after stop: {}", host, switchStatus, e);
                    return null;
                }
                if (e != null) {
                    stopAndReleaseResources();
                    return humanReadableMessage(e);
                }
                assert switchStatus != null : "a request that did not fail returned a status";
                if (sampleAggregator.processResponse(switchStatus.energyStatus())) {
                    stopAndReleaseResources();
                    return "Sample count exceeded max size " + MAX_SAMPLE_COUNT;
                }
                scheduleNextSample(sampleStartTime);
                return null;
            });
            if (errorMessage != null) {
                logger.info("[{}] Consumption sampling failed: {}", host, errorMessage);
                errorHandler.accept(errorMessage);
            }
        }

        private void scheduleNextSample(Instant sampleStartTime) {
            var delayUntilNextSample = Duration.between(timeProvider.currentInstant(), sampleStartTime.plus(SAMPLING_PERIOD));
            if (delayUntilNextSample.isNegative()) {
                delayUntilNextSample = Duration.ZERO;
            }
            logger.debug("[{}] Processed, next sample in {}", host, delayUntilNextSample);
            nextSamplingSchedule = executor.schedule(delayUntilNextSample, this::sample);
        }

        private boolean isRunning() {
            return inLock(lock, () -> sampleAggregator != null);
        }

        private void stopAndReleaseResources() {
            closeSafelyIfNotNull(logger, nextSamplingSchedule);
            nextSamplingSchedule = null;
            sampleAggregator = null;
        }
    }

    class SampleAggregator {
        public static final int MAX_SAMPLE_COUNT = 10_000;

        private final TreeMap<Long, Double> consumptionByEpochSec = new TreeMap<>();

        @SuppressWarnings("TypeMayBeWeakened")
        public boolean processResponse(SwitchEnergyStatus switchEnergyStatus) {
            var startOfConsumptionMinuteSpochTimeSec = switchEnergyStatus.endOfNewestMinuteEpochTimeSec() - 60;
            for (Double consumption : switchEnergyStatus.mWHoursByMinute()) {
                var previousValue = consumptionByEpochSec.putIfAbsent(startOfConsumptionMinuteSpochTimeSec, consumption);
                if (logger.isDebugEnabled() && previousValue == null) {
                    logger.debug("[{}] Added sample {}->{}", host, Instant.ofEpochSecond(startOfConsumptionMinuteSpochTimeSec), consumption);
                }
                startOfConsumptionMinuteSpochTimeSec -= 60;
            }
            return consumptionByEpochSec.size() > MAX_SAMPLE_COUNT;
        }

        public Optional<ConsumptionCurve> generateConsumptionCurve() {
            if (consumptionByEpochSec.isEmpty()) {
                return Optional.empty();
            }
            var sampleListBuilder = ImmutableList.<Double>builderWithExpectedSize(consumptionByEpochSec.size() * 12 / 10);
            long curTime = consumptionByEpochSec.firstKey();
            long endTime = consumptionByEpochSec.lastKey();
            while (curTime <= endTime) {
                // find the entry nearest to the current time
                Map.Entry<Long, Double> floorEntry = consumptionByEpochSec.floorEntry(curTime);
                Map.Entry<Long, Double> ceilingEntry = consumptionByEpochSec.ceilingEntry(curTime);
                long distanceToFloor = curTime - floorEntry.getKey();
                long distanceToCeiling = ceilingEntry.getKey() - curTime;
                assert distanceToFloor >= 0 && distanceToCeiling >= 0;
                sampleListBuilder.add(distanceToFloor < distanceToCeiling ? floorEntry.getValue() : ceilingEntry.getValue());
                // next minute
                curTime += 60;
            }
            return Optional.of(new ConsumptionCurve(Instant.ofEpochSecond(consumptionByEpochSec.firstKey()), sampleListBuilder.build()));
        }
    }
}
