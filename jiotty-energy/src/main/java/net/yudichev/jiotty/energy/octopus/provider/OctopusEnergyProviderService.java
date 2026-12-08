package net.yudichev.jiotty.energy.octopus.provider;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.inject.BindingAnnotation;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.graph.server.BaseGraphBasedServer;
import net.yudichev.jiotty.common.graph.server.GraphRunner;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage;
import net.yudichev.jiotty.common.observer.ConcurrentObservableValue;
import net.yudichev.jiotty.common.observer.ObservableValue;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.connector.octopusenergy.AccountProperty;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
import net.yudichev.jiotty.connector.octopusenergy.CostedReading;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeter;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeterPoint;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountData;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountService;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.Product;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.StandingCharge;
import net.yudichev.jiotty.energy.PriceResult;
import net.yudichev.jiotty.energy.Prices;
import net.yudichev.jiotty.energy.TariffTimeline;
import net.yudichev.jiotty.energy.octopus.AccountFetchResult;
import net.yudichev.jiotty.energy.octopus.EnergyProviderService;
import net.yudichev.jiotty.energy.octopus.FetchHistory;
import net.yudichev.jiotty.energy.octopus.ForecastEnergyPriceService;
import net.yudichev.jiotty.energy.octopus.MeterPoint;
import net.yudichev.jiotty.energy.octopus.OctopusAccountDetails;
import net.yudichev.jiotty.energy.octopus.OctopusPriceSlots;
import net.yudichev.jiotty.energy.octopus.OctopusStreams;
import net.yudichev.jiotty.energy.octopus.OctopusTariffCode;
import net.yudichev.jiotty.energy.octopus.PriceResults;
import net.yudichev.jiotty.energy.octopus.RateSchedule;
import net.yudichev.jiotty.energy.octopus.TariffUnitPrices;
import net.yudichev.jiotty.energy.octopus.UnitPrice;
import net.yudichev.jiotty.energy.octopus.provider.AccountState.Loaded;
import net.yudichev.jiotty.energy.octopus.provider.AccountState.Unavailable;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.inject.Bindings.Rng;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.FilteringConsumer.filtering;
import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;
import static net.yudichev.jiotty.energy.octopus.Bindings.ExecutorProvider;
import static net.yudichev.jiotty.energy.octopus.Bindings.ForwardWindow;

/// The single source of truth for the prices and account details of one Octopus account. It runs a graph of the account ([AccountNode]), the agreements in
/// the forward window ([AgreementWindowNode]), where the prices of each tariff of those agreements come from ([TariffSourcesNode]), the prices of each
/// tariff ([TariffPricesNode]), the forecast that extends dynamic prices ([ForecastNode]), the [TariffTimeline] ([TariffTimelineNode]) and the prices
/// joined across the switches between the agreements ([JoinedPricesNode]). The forward window is the period ahead of now set with
/// [OctopusEnergyPriceServiceModule.Builder#setForwardWindow].
///
/// After each wave it publishes the [TariffTimeline], then the joined [Prices] or the failure published in their place, then the next refresh time, then
/// the trimmed [OctopusAccountDetails] to [#subscribeToAccountDetails] subscribers. Until a fetch has succeeded, each failed attempt publishes
/// [AccountFetchResult.Failed] and a [Failure.PriceRetrievalError]; consecutive identical failures (same [HumanReadableExceptionMessage]) are deduplicated,
/// so a run of identical failures produces a single notification regardless of how many retries or polls it spanned. Once a fetch has succeeded, a failed
/// one publishes nothing and is logged.
///
/// A panic of the graph is reported to the [TaskFailureReporter], and the rebuilt graph starts from the results that subscribers hold: it keeps the loaded
/// account and the [LatestForecasts], and calls Octopus at most as often as the poll and retry intervals allow, counting the calls of the graph before it.
final class OctopusEnergyProviderService extends BaseGraphBasedServer implements EnergyProviderService {
    private static final Logger logger = LogManager.getLogger(OctopusEnergyProviderService.class);

    /// What a panic of the graph is reported to the [TaskFailureReporter] as.
    static final String GRAPH_TASK_NAME = "Running the Octopus provider graph";
    /// How far back [#latestConsumptionInstant] looks for the latest published consumption slot. This period is longer than Octopus' worst-case delay in
    /// publishing a reading (hours to ~48 h), so a meter that is still reporting always has a published reading inside it.
    @VisibleForTesting
    static final Duration RECENT_READINGS_SEARCH_WINDOW = Duration.ofDays(14);
    /// The length of the tail of the range, the part that ends where the range ends, that [#queryLatestCostedReading] reads first. Octopus take longer to
    /// answer a longer readings query, and they price a reading within about 48 hours of its slot. A range that ends at the meter's latest published reading
    /// therefore has its latest priced reading in its tail.
    @VisibleForTesting
    static final Duration COSTED_READING_TAIL_LENGTH = Duration.ofDays(3);

    private final OctopusEnergy octopusEnergy;
    private final Provider<OctopusAccountService> accountServiceProvider;
    private final TaskFailureReporter taskFailureReporter;
    /// Slot cache backing the `query*` methods, shared with every other reader of the same streams. Each query defines (idempotently) its [OctopusStreams]
    /// stream and reads the requested range, so a past slot is fetched from Octopus at most once across every caller and process restart.
    private final TimeSeriesCache cache;
    private final AccountNodeImpl.Factory accountNodeFactory;
    private final AgreementWindowNodeImpl.Factory agreementWindowNodeFactory;
    private final TariffSourcesNodeImpl.Factory tariffSourcesNodeFactory;
    private final ForecastNodeImpl.Factory forecastNodeFactory;
    private final JoinedPricesNodeImpl.Factory joinedPricesNodeFactory;
    /// The latest result, `null` until the first one is produced. Concurrent because [#getPrices()] reads it on the thread that calls [#getPrices()].
    private final ConcurrentObservableValue<@Nullable PriceResult> priceResult;
    /// When the joined [Prices] are next expected to reach further than they do now; `null` until a priced tariff has reported its next refresh time.
    private final ObservableValue<@Nullable Instant> nextRefreshTime = ObservableValue.simple(null);
    /// The agreements that overlap the forward window and how each is priced; `null` until every one of them has been resolved once.
    private final ObservableValue<@Nullable TariffTimeline> tariffTimeline = ObservableValue.simple(null);
    /// The latest account-fetch outcome, `null` until the first one is produced.
    private final ObservableValue<@Nullable AccountFetchResult> accountResult = ObservableValue.simple(null);
    /// Kept across the graphs that this server builds, so that the [AccountNode] of a graph rebuilt after a panic spaces its first poll from the latest one.
    private final FetchHistory accountFetchHistory = new FetchHistory();
    /// Kept across the graphs that this server builds, so that a graph rebuilt after a panic resolves a failed tariff again, and calls Octopus for it, at
    /// the earliest [OctopusPriceSlots#FAILURE_RETRY_DELAY] after the failure.
    private final ResolutionHistory resolutionHistory = new ResolutionHistory();
    /// Kept across the graphs that this server builds, so that the first prices of a graph rebuilt after a panic carry the forecast, which
    /// [ForecastEnergyPriceService] delivers only later.
    private final LatestForecasts latestForecasts = new LatestForecasts();

    private OctopusAccountService accountService;
    /// The [AccountState] of the account details last published to the subscribers of [#subscribeToAccountDetails]; `null` until the first are published.
    /// A graph rebuilt after a panic starts from it.
    private @Nullable AccountState publishedAccountState;
    /// The timeline last published to the subscribers of [#subscribeToTariffTimeline]; `null` until the first is published. A graph rebuilt after a panic
    /// starts from it.
    private @Nullable TariffTimeline publishedTimeline;
    /// The result last published to the subscribers of [#subscribeToPrices]; `null` until the first is published.
    private @Nullable PriceResult publishedResult;
    /// The refresh time last published to the subscribers of [#subscribeToNextRefreshTime]; `null` until the first is published.
    private @Nullable Instant publishedRefreshTime;
    /// Created in [#createNodes]; `null` until then, and from a panic until the graph is next created.
    private @Nullable PublishedNodes publishedNodes;

    /// @param forwardWindow       how far ahead of now the agreements are joined; a non-positive value fails the construction
    /// @param accountPollInterval the interval between account fetches; a non-positive value fails the construction
    @Inject
    public OctopusEnergyProviderService(@ExecutorProvider Provider<SchedulingExecutor> executorProvider,
                                        CurrentDateTimeProvider timeProvider,
                                        @Rng DoubleSupplier backoffRng,
                                        OctopusEnergy octopusEnergy,
                                        @Dependency Provider<OctopusAccountService> accountServiceProvider,
                                        @ForwardWindow Duration forwardWindow,
                                        @AccountNodeImpl.AccountPollInterval Duration accountPollInterval,
                                        TimeSeriesCache cache,
                                        TaskFailureReporter taskFailureReporter,
                                        AccountNodeImpl.Factory accountNodeFactory,
                                        AgreementWindowNodeImpl.Factory agreementWindowNodeFactory,
                                        TariffSourcesNodeImpl.Factory tariffSourcesNodeFactory,
                                        ForecastNodeImpl.Factory forecastNodeFactory,
                                        JoinedPricesNodeImpl.Factory joinedPricesNodeFactory) {
        super(executorProvider, timeProvider, backoffRng);
        checkArgument(forwardWindow.isPositive(), "forwardWindow must be positive: %s", forwardWindow);
        checkArgument(accountPollInterval.isPositive(), "accountPollInterval must be positive: %s", accountPollInterval);
        this.octopusEnergy = checkNotNull(octopusEnergy);
        this.accountServiceProvider = checkNotNull(accountServiceProvider);
        this.cache = checkNotNull(cache);
        this.taskFailureReporter = checkNotNull(taskFailureReporter);
        this.accountNodeFactory = checkNotNull(accountNodeFactory);
        this.agreementWindowNodeFactory = checkNotNull(agreementWindowNodeFactory);
        this.tariffSourcesNodeFactory = checkNotNull(tariffSourcesNodeFactory);
        this.forecastNodeFactory = checkNotNull(forecastNodeFactory);
        this.joinedPricesNodeFactory = checkNotNull(joinedPricesNodeFactory);
        priceResult = ObservableValue.concurrent(null, e -> taskFailureReporter.onTaskException("Delivering the Octopus prices", e));
    }

    @Override
    protected void doStart0() {
        accountService = accountServiceProvider.get();
    }

    /// Closes the graph and then the account service, in one task queued on the executor. The [AccountNode] of the graph cancels its running fetch as it
    /// closes. The teardown that [BaseGraphBasedServer] queues afterwards finds the graph already closed.
    @Override
    protected void doStop0() {
        OctopusAccountService accountService = this.accountService;
        executor().execute(name(), () -> {
            stopSync();
            closeSafelyIfNotNull(logger, accountService);
        });
    }

    @Override
    public Optional<PriceResult> getPrices() {
        // Approved poll: EnergyPriceService.getPrices().
        return whenStartedOr(() -> Optional.ofNullable(priceResult.get()), Optional::empty, "getPrices");
    }

    @Override
    public Closeable subscribeToPrices(Consumer<PriceResult> consumer) {
        return whenStartedOr(() -> priceResult.subscribe(filtering(consumer, Objects::nonNull)), Closeable::noop, "subscribeToPrices");
    }

    @Override
    public Closeable subscribeToNextRefreshTime(Consumer<Instant> consumer) {
        return whenStartedOr(() -> nextRefreshTime.subscribe(executor(), filtering(consumer, Objects::nonNull)),
                             Closeable::noop,
                             "subscribeToNextRefreshTime");
    }

    @Override
    public Closeable subscribeToTariffTimeline(Consumer<TariffTimeline> consumer) {
        return whenStartedOr(() -> tariffTimeline.subscribe(executor(), filtering(consumer, Objects::nonNull)),
                             Closeable::noop,
                             "subscribeToTariffTimeline");
    }

    @Override
    public Closeable subscribeToAuthState(Consumer<AuthState> consumer) {
        return whenStartedOr(() -> accountService.subscribeToAuthState(consumer), Closeable::noop, "subscribeToAuthState");
    }

    @Override
    public Closeable subscribeToAccountDetails(Consumer<AccountFetchResult> consumer) {
        return whenStartedOr(() -> accountResult.subscribe(executor(), filtering(consumer, Objects::nonNull)),
                             Closeable::noop,
                             "subscribeToAccountDetails");
    }

    @Override
    public CompletableFuture<ImmutableMap<Instant, ConsumptionRow>> queryConsumption(String userId, String mpan, String meterSerial, Instant from, Instant to) {
        return whenStartedOr(() -> OctopusStreams.defineConsumptionStream(cache, accountService, userId, mpan, meterSerial).readRange(from, to),
                             CompletableFuture::new,
                             "queryConsumption");
    }

    /// Reads the prices through the [RateSchedule] that the tariff's product details call for, with
    /// [OctopusStreams#defineClassifiedUnitPricesStream].
    @Override
    public CompletableFuture<TariffUnitPrices> queryUnitPrices(String productCode, String tariffCode, Instant from, Instant to) {
        return whenStartedOr(() -> OctopusStreams.defineClassifiedUnitPricesStream(cache, octopusEnergy, timeProvider, productCode, tariffCode, executor())
                                                 .readRange(from, to)
                                                 .thenApplyAsync(OctopusEnergyProviderService::toTariffUnitPrices, executor()),
                             CompletableFuture::new,
                             "queryUnitPrices");
    }

    /// @return [TariffUnitPrices.NotPublished] when any slot has an empty price, which the stream caches only for a tariff whose rates cannot be read, and
    ///         [TariffUnitPrices.Published] with each slot's price otherwise
    private static TariffUnitPrices toTariffUnitPrices(ImmutableMap<Instant, UnitPrice> unitPricesBySlot) {
        var pricesBySlot = ImmutableMap.<Instant, Double>builderWithExpectedSize(unitPricesBySlot.size());
        for (Map.Entry<Instant, UnitPrice> entry : unitPricesBySlot.entrySet()) {
            OptionalDouble price = entry.getValue().pencePerKwhIncVat();
            if (price.isEmpty()) {
                return TariffUnitPrices.NotPublished.INSTANCE;
            }
            pricesBySlot.put(entry.getKey(), price.getAsDouble());
        }
        return new TariffUnitPrices.Published(pricesBySlot.build());
    }

    @Override
    public CompletableFuture<ImmutableMap<Instant, StandingCharge>> queryStandingCharges(String productCode, String tariffCode, Instant from, Instant to) {
        return whenStartedOr(() -> OctopusStreams.defineStandingChargesStream(cache, regionService(tariffCode), timeProvider, productCode, tariffCode)
                                                 .readRange(from, to),
                             CompletableFuture::new,
                             "queryStandingCharges");
    }

    private OctopusRegionService regionService(String tariffCode) {
        return octopusEnergy.region(OctopusTariffCode.region(tariffCode));
    }

    @Override
    public CompletableFuture<List<Product>> queryProducts(Instant availableAt) {
        return whenStartedOr(() -> octopusEnergy.listProducts(availableAt), CompletableFuture::new, "queryProducts");
    }

    @Override
    public CompletableFuture<ProductDetails> queryProductDetails(String code) {
        return whenStartedOr(() -> octopusEnergy.getProductDetails(code), CompletableFuture::new, "queryProductDetails");
    }

    @Override
    public CompletableFuture<List<CostedReading>> queryCostedConsumption(String mpan, Instant from, Instant lastSlotStart) {
        return whenStartedOr(() -> accountService.getCostedConsumption(mpan, from, lastSlotStart), CompletableFuture::new, "queryCostedConsumption");
    }

    @Override
    public CompletableFuture<Optional<CostedReading>> queryLatestCostedReading(String mpan, Instant since, Instant until) {
        checkArgument(since.isBefore(until), "since must be before until");
        return whenStartedOr(() -> {
            // The second read goes to the OctopusAccountService that served the first, even if a restart has since replaced the accountService field.
            OctopusAccountService accountService = this.accountService;
            Instant tailStart = until.minus(COSTED_READING_TAIL_LENGTH);
            if (!since.isBefore(tailStart)) {
                return accountService.getLatestCostedReading(mpan, since, until);
            }
            // A priced reading in the tail is later than any before it, so the rest of the range is read only when the tail holds none.
            return accountService.getLatestCostedReading(mpan, tailStart, until)
                                 .thenComposeAsync(tailReading -> tailReading.isPresent()
                                                                  ? completedFuture(tailReading)
                                                                  : accountService.getLatestCostedReading(mpan, since, tailStart),
                                                   executor());
        }, CompletableFuture::new, "queryLatestCostedReading");
    }

    @Override
    public CompletableFuture<Optional<Instant>> latestConsumptionInstant(String mpan, String meterSerial) {
        // Calls the connector directly, as EnergyProviderService#latestConsumptionInstant requires.
        return whenStartedOr(() -> {
            Instant now = timeProvider.currentInstant();
            return accountService.getConsumption(mpan, meterSerial, now.minus(RECENT_READINGS_SEARCH_WINDOW), now)
                                 .thenApply(rows -> rows.stream().map(ConsumptionRow::intervalStart).max(Comparator.naturalOrder()));
        }, CompletableFuture::new, "latestConsumptionInstant");
    }

    /// Returns the value of `action` while this service is started. Once this service has stopped, this method returns the value of
    /// `stoppedResultSupplier` and logs that the call of `methodName` was ignored. Before the first start, it throws [IllegalStateException].
    ///
    /// @param <T> the type of the value that this method returns
    private <T> T whenStartedOr(Supplier<T> action, Supplier<T> stoppedResultSupplier, String methodName) {
        return whenNotLifecycling(() -> {
            if (isStartedPlain()) {
                return action.get();
            }
            checkState(accountService != null, "%s is not started", this);
            logger.debug("Ignoring {}: the service is stopped", methodName);
            return stoppedResultSupplier.get();
        });
    }

    /// Whether the account poll retries `failure`: every failure except one with a [JsonProcessingException] in its causal chain, a response that arrived but
    /// could not be parsed.
    public static boolean isRetryablePollFailure(Throwable failure) {
        return findInCausalChain(failure, JsonProcessingException.class).isEmpty();
    }

    @Override
    protected void createNodes(GraphRunner graphRunner, NodeRegistrator registrator) {
        AccountNode accountNode = registrator.register(
                accountNodeFactory.create(graphRunner, accountService, accountFetchHistory, Optional.ofNullable(publishedAccountState)));
        AgreementWindowNode agreementWindowNode = registrator.register(agreementWindowNodeFactory.create(graphRunner, accountNode));
        TariffSourcesNode tariffSourcesNode = registrator.register(tariffSourcesNodeFactory.create(graphRunner, agreementWindowNode, resolutionHistory));
        TariffPricesNode tariffPricesNode = registrator.register(new TariffPricesNodeImpl(graphRunner, tariffSourcesNode));
        ForecastNode forecastNode = registrator.register(forecastNodeFactory.create(graphRunner, agreementWindowNode, tariffSourcesNode, latestForecasts));
        TariffTimelineNode tariffTimelineNode = registrator.register(new TariffTimelineNodeImpl(graphRunner,
                                                                                                agreementWindowNode,
                                                                                                tariffSourcesNode,
                                                                                                Optional.ofNullable(publishedTimeline)));
        JoinedPricesNode joinedPricesNode = registrator.register(joinedPricesNodeFactory.create(graphRunner,
                                                                                                accountNode,
                                                                                                agreementWindowNode,
                                                                                                tariffPricesNode,
                                                                                                forecastNode,
                                                                                                tariffTimelineNode));
        publishedNodes = new PublishedNodes(accountNode, tariffTimelineNode, joinedPricesNode);
    }

    /// Publishes the timeline before any prices built from it, then the result and the next refresh time, each unless subscribers already hold it, then the
    /// account details once per [AccountState]. Publishes nothing from a panic until the graph is next created.
    @Override
    protected void recordState() {
        PublishedNodes nodes = publishedNodes;
        if (nodes == null) {
            return;
        }
        TariffTimeline timeline = nodes.tariffTimelineNode().timeline();
        if (timeline != null && !timeline.equals(publishedTimeline)) {
            logger.info("Tariff timeline now {}", timeline);
            publishedTimeline = timeline;
            tariffTimeline.accept(timeline);
        }
        PriceResult result = nodes.joinedPricesNode().result();
        if (result != null && !PriceResults.isUnchanged(result, publishedResult)) {
            switch (result) {
                case Prices prices -> logger.info("Prices now from {} till {}", prices.profileStart(), prices.profileEnd());
                case Failure failure -> logger.info("Price failure: {}", failure);
            }
            publishedResult = result;
            priceResult.accept(result);
        }
        Instant refreshTime = nodes.joinedPricesNode().nextRefreshTime();
        if (refreshTime != null && !refreshTime.equals(publishedRefreshTime)) {
            publishedRefreshTime = refreshTime;
            nextRefreshTime.accept(refreshTime);
        }
        AccountState accountState = nodes.accountNode().state();
        if (accountState != null && accountState != publishedAccountState) {
            publishedAccountState = accountState;
            accountResult.accept(switch (accountState) {
                case Loaded loaded -> new AccountFetchResult.Loaded(toAccountDetails(loaded.account()));
                case Unavailable(Throwable cause) -> new AccountFetchResult.Failed(cause);
            });
        }
    }

    private static OctopusAccountDetails toAccountDetails(OctopusAccountData account) {
        ImmutableList.Builder<MeterPoint> meterPoints = ImmutableList.builder();
        for (AccountProperty property : account.properties()) {
            for (ElectricityMeterPoint meterPoint : property.electricityMeterPoints()) {
                MeterPoint.Builder builder = MeterPoint.builder()
                                                       .setMpan(meterPoint.mpan())
                                                       .setTariffs(meterPoint.tariffs())
                                                       .setExport(meterPoint.isExport());
                for (ElectricityMeter meter : meterPoint.meters()) {
                    builder.addMeterSerials(meter.serialNumber());
                }
                meterPoints.add(builder.build());
            }
        }
        return new OctopusAccountDetails(meterPoints.build());
    }

    @Override
    protected boolean handlePanic(@Nullable String message, @Nullable Throwable cause) {
        publishedNodes = null;
        taskFailureReporter.onTaskException(GRAPH_TASK_NAME, new IllegalStateException(message, cause));
        return true;
    }

    /// Qualifies the [OctopusAccountService] provider. [#doStart0()] obtains a new instance from it on each start, since [#doStop0()] closes the previous one.
    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    public @interface Dependency {
    }

    /// The nodes of one graph whose values are published to subscribers after each wave.
    private record PublishedNodes(AccountNode accountNode, TariffTimelineNode tariffTimelineNode, JoinedPricesNode joinedPricesNode) {
    }
}
