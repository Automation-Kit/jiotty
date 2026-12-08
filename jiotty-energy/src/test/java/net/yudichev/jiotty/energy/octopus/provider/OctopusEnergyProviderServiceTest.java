package net.yudichev.jiotty.energy.octopus.provider;

import com.fasterxml.jackson.core.JsonParseException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.backoff.RetryableOperationExecutor;
import net.yudichev.jiotty.common.inject.Bindings.Rng;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.connector.octopusenergy.AccountProperty;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
import net.yudichev.jiotty.connector.octopusenergy.CostLine;
import net.yudichev.jiotty.connector.octopusenergy.CostLineConsumer;
import net.yudichev.jiotty.connector.octopusenergy.CostedReading;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeter;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeterPoint;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountData;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountService;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.Product;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.StandardUnitRate;
import net.yudichev.jiotty.connector.octopusenergy.StandingCharge;
import net.yudichev.jiotty.connector.octopusenergy.Tariff;
import net.yudichev.jiotty.energy.EnergyPriceService;
import net.yudichev.jiotty.energy.PriceProfile;
import net.yudichev.jiotty.energy.PriceResult;
import net.yudichev.jiotty.energy.Prices;
import net.yudichev.jiotty.energy.TariffPeriod;
import net.yudichev.jiotty.energy.TariffPricing;
import net.yudichev.jiotty.energy.TariffTimeline;
import net.yudichev.jiotty.energy.octopus.AccountFetchResult;
import net.yudichev.jiotty.energy.octopus.MeterPoint;
import net.yudichev.jiotty.energy.octopus.OctopusAccountDetails;
import net.yudichev.jiotty.energy.octopus.OctopusPriceSlots;
import net.yudichev.jiotty.energy.octopus.OctopusTariffPriceService;
import net.yudichev.jiotty.energy.octopus.OctopusTariffPriceServiceRegistry;
import net.yudichev.jiotty.energy.octopus.PriceForecastServiceRegistry;
import net.yudichev.jiotty.energy.octopus.TariffPriceSource;
import net.yudichev.jiotty.energy.octopus.TariffUnitPrices;
import net.yudichev.jiotty.energy.octopus.TestPrices;
import net.yudichev.jiotty.energy.octopus.provider.ProviderTestFixtures.FakeForecastPriceService;
import net.yudichev.jiotty.timeseriescache.InMemoryTimeSeriesCache;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.google.common.base.Throwables.getCausalChain;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static net.yudichev.jiotty.common.lang.CompletableFutures.failure;
import static net.yudichev.jiotty.common.lang.EvenMoreObjects.mapIfNotNull;
import static net.yudichev.jiotty.energy.octopus.OctopusPriceSlots.FAILURE_RETRY_DELAY;
import static net.yudichev.jiotty.energy.octopus.OctopusTariffCode.productCode;
import static net.yudichev.jiotty.energy.octopus.TestPrices.FORWARD_WINDOW;
import static net.yudichev.jiotty.energy.octopus.TestPrices.FORWARD_WINDOW_SLOTS;
import static net.yudichev.jiotty.energy.octopus.TestPrices.createFlatPrices;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.ECONOMY_7_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createFlexibleProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createVariants;
import static net.yudichev.jiotty.energy.octopus.TestRates.createRate;
import static net.yudichev.jiotty.energy.octopus.provider.OctopusEnergyProviderService.GRAPH_TASK_NAME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OctopusEnergyProviderServiceTest {

    private static final String ACCOUNT_ID = "A-AAAAAAAA";
    private static final String API_KEY = "sk_test_xxxxxxxxxxxx";
    private static final String MPAN = "9999999999999";
    private static final String METER_SERIAL = "99XXX99999";
    private static final Instant COSTED_READING_SINCE = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant COSTED_READING_UNTIL = Instant.parse("2024-01-08T00:00:00Z");
    private static final String AGILE_TARIFF_A = "E-1R-AGILE-23-12-06-A";
    private static final String AGILE_PRODUCT = productCode(AGILE_TARIFF_A);
    private static final String AGILE_TARIFF_B = "E-1R-AGILE-23-12-06-B";
    private static final String TRACKER_TARIFF_A = "E-1R-SILVER-24-12-31-A";
    private static final double DAY_PRICE = 34.4638;
    private static final double NIGHT_PRICE = 9.9;
    private static final String AGILE_NAME = "Agile Octopus";
    private static final String FLEXIBLE_NAME = "Flexible Octopus";
    private static final String IOG_NAME = "Intelligent Octopus Go";
    private static final Duration ACCOUNT_POLL_INTERVAL = Duration.ofHours(1);
    private static final Instant TARIFF_VALID_FROM = Instant.parse("2020-01-01T00:00:00Z");
    private static final Instant TARIFF_VALID_TO = Instant.parse("2099-01-01T00:00:00Z");
    /// The clock's time when each test starts, which is when the first account poll runs.
    private static final Instant START = Instant.parse("2024-01-01T10:00:00Z");
    /// A switch between agreements inside [TestPrices#FORWARD_WINDOW] from [#START].
    private static final Instant SWITCH = Instant.parse("2024-01-03T00:00:00Z");
    private static final int SLOTS_TO_SWITCH = 76;
    /// The poll interval of a service started by [#startShortPollingServiceWithAgileAPricesAndAForecast()], short enough that its second poll comes while
    /// the prices of the first are still current.
    private static final Duration SHORT_POLL_INTERVAL = Duration.ofMinutes(1);
    /// Longer than the first delay before a panicked graph is rebuilt, and shorter than [#SHORT_POLL_INTERVAL].
    private static final Duration REBUILD_WAIT = Duration.ofSeconds(1);
    /// The value of the [Rng] supplier given to the service and to its [AccountNodeImpl].
    private static final double RNG_VALUE = 0.5;
    private final InMemoryTimeSeriesCache cache = new InMemoryTimeSeriesCache();
    private final ListenerBackedTaskExceptionHandlerRegistry taskFailureRegistry = new ListenerBackedTaskExceptionHandlerRegistry();
    private ProgrammableClock clock;
    @Mock
    private OctopusEnergy octopusEnergy;
    @Mock
    private OctopusAccountService accountService;
    @Mock
    private OctopusRegionService regionService;
    @Mock
    private OctopusTariffPriceServiceRegistry tariffRegistry;
    @Mock
    private PriceForecastServiceRegistry priceForecastRegistry;
    private FakeTariffPriceService agileRegionA;
    private FakeTariffPriceService agileRegionB;
    private FakeTariffPriceService flexibleRegionA;
    private FakeForecastPriceService forecastRegionA;
    private FakeForecastPriceService forecastRegionB;
    private OctopusEnergyProviderService service;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        clock.setTime(START);
        SchedulingExecutor executor = clock.createSingleThreadedSchedulingExecutor("provider");

        agileRegionA = new FakeTariffPriceService();
        agileRegionB = new FakeTariffPriceService();
        flexibleRegionA = new FakeTariffPriceService();
        var iogRegionA = new FakeTariffPriceService();
        forecastRegionA = new FakeForecastPriceService();
        forecastRegionB = new FakeForecastPriceService();

        lenient().when(octopusEnergy.account(ACCOUNT_ID, API_KEY)).thenReturn(accountService);
        lenient().when(tariffRegistry.forTariff(AGILE_TARIFF_A)).thenReturn(createPricedSource(agileRegionA, TariffPricing.DYNAMIC, false, AGILE_NAME));
        lenient().when(tariffRegistry.forTariff(AGILE_TARIFF_B)).thenReturn(createPricedSource(agileRegionB, TariffPricing.DYNAMIC, false, AGILE_NAME));
        lenient().when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE))
                 .thenReturn(createPricedSource(flexibleRegionA, TariffPricing.PUBLISHED, false, FLEXIBLE_NAME));
        lenient().when(tariffRegistry.forTariff(IOG_TARIFF_CODE)).thenReturn(createPricedSource(iogRegionA, TariffPricing.PUBLISHED, true, IOG_NAME));
        lenient().when(tariffRegistry.forTariff(TRACKER_TARIFF_A)).thenReturn(completedFuture(new TariffPriceSource.Unsupported("Octopus Tracker")));
        lenient().when(priceForecastRegistry.forRegion('A')).thenReturn(forecastRegionA);
        lenient().when(priceForecastRegistry.forRegion('B')).thenReturn(forecastRegionB);

        service = createService(executor);
    }

    // ---- Price routing ----

    @Test
    void initialAgileTariff_routesToCorrectDelegates() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));

        service.start();
        clock.tick();

        assertThat(agileRegionA.subscribers).hasSize(1);
        assertThat(forecastRegionA.subscribers()).hasSize(1);
        assertThat(agileRegionB.subscribers).isEmpty();

        // The tariff's price service publishes, and the service delivers its prices to subscribers.
        List<PriceResult> deliveries = new ArrayList<>();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        Prices realPrices = prices("10:00", 1, 5.0);
        agileRegionA.publish(realPrices);
        clock.tick();

        assertThat(deliveries).containsExactly(realPrices);
    }

    @Test
    void forecastPricesArrive_areAppendedAfterTheRealOnes() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();
        List<PriceResult> deliveries = new ArrayList<>();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        agileRegionA.publish(prices("10:00", 1, 5.0));
        clock.tick();
        forecastRegionA.publish(prices("10:00", 0, 7.0, 9.0));
        clock.tick();

        assertThat(deliveries).last().isEqualTo(prices("10:00", 1, 5.0, 9.0));
    }

    @Test
    void exportMeterPointFirst_tariffTakenFromImportMeter() {
        // Export meter point listed first (region A), import meter point second (region B). Region/tariff must come from the import meter even though the
        // export meter is listed first.
        when(accountService.getAccount()).thenReturn(completedFuture(accountWithExportThenImport(AGILE_TARIFF_A, AGILE_TARIFF_B)));

        service.start();
        clock.tick();

        assertThat(agileRegionB.subscribers).describedAs("routed to the import meter's tariff/region").hasSize(1);
        assertThat(forecastRegionB.subscribers()).hasSize(1);
        assertThat(agileRegionA.subscribers).describedAs("export meter's tariff/region must be ignored").isEmpty();
        assertThat(forecastRegionA.subscribers()).isEmpty();
    }

    @Test
    void exportMeterPointOnly_isARetrievalError() {
        ElectricityMeterPoint exportMeterPoint = meterPoint(true, createTariffOverTheTestWindow(AGILE_TARIFF_A));
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithMeterPoints(exportMeterPoint)));
        List<PriceResult> deliveries = new ArrayList<>();

        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        assertThat(deliveries).singleElement().isInstanceOf(EnergyPriceService.Failure.PriceRetrievalError.class);
        assertThat(agileRegionA.subscribers).isEmpty();
    }

    @Test
    void tariffChange_reroutesOctopusDelegate() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));

        service.start();
        clock.tick();
        assertThat(agileRegionA.subscribers).hasSize(1);

        // Next poll: the account's agreements are now on tariff B (different region).
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_B)));
        advanceToPoll(1);

        assertThat(agileRegionA.subscribers).describedAs("old subscription closed").isEmpty();
        assertThat(agileRegionB.subscribers).describedAs("new subscription opened").hasSize(1);
        assertThat(forecastRegionA.subscribers()).describedAs("old forecast subscription closed").isEmpty();
        assertThat(forecastRegionB.subscribers()).describedAs("new forecast subscription opened").hasSize(1);
    }

    /// The forecast fills slots past the real prices but never makes the real ones reach further, so the next refresh time is the one that the Agile
    /// tariff's [OctopusTariffPriceService] reports.
    @Test
    void agileTariffRefreshTime_isForwardedToSubscribers() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();

        List<Instant> deliveries = new ArrayList<>();
        service.subscribeToNextRefreshTime(deliveries::add);
        clock.tick();
        assertThat(deliveries).describedAs("nothing until the tariff's price service reports a refresh time").isEmpty();

        agileRegionA.publishRefreshTime(Instant.parse("2024-01-02T16:00:00Z"));
        clock.tick();
        assertThat(deliveries).containsExactly(Instant.parse("2024-01-02T16:00:00Z"));

        // after the account moves to AGILE_TARIFF_B, the refresh time of its price service is delivered
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_B)));
        advanceToPoll(1);
        agileRegionB.publishRefreshTime(Instant.parse("2024-01-03T16:00:00Z"));
        clock.tick();
        assertThat(deliveries).containsExactly(Instant.parse("2024-01-02T16:00:00Z"), Instant.parse("2024-01-03T16:00:00Z"));
    }

    @Test
    void accountFetchFailure_emitsPriceRetrievalError() {
        // With no retries, a failed account fetch is delivered to price subscribers as a PriceRetrievalError carrying the cause.
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        assertThat(deliveries).singleElement().isInstanceOfSatisfying(EnergyPriceService.Failure.PriceRetrievalError.class,
                                                                      err -> assertThat(err.cause()).hasMessageContaining("octopus is down"));
    }

    @Test
    void identicalFailureMessage_isDeduplicated() {
        // Same exception type + message on the second poll → dedup suppresses the second emission.
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        assertThat(deliveries).hasSize(1);

        // Next poll: same outage continues, identical exception text.
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(1);

        assertThat(deliveries).describedAs("dedup should suppress a second identical PriceRetrievalError").hasSize(1);
    }

    @Test
    void differentFailureMessage_isNotDeduplicated() {
        when(accountService.getAccount()).thenReturn(failure("octopus 500"));

        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        assertThat(deliveries).hasSize(1);

        when(accountService.getAccount()).thenReturn(failure("connection reset"));
        advanceToPoll(1);

        assertThat(deliveries).describedAs("a different exception message should fire a fresh PriceRetrievalError").hasSize(2);
    }

    @Test
    void failedFirstLoadThenSuccess_routesToTheTariff() {
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        assertThat(deliveries).hasSize(1);

        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        advanceToPoll(1);

        assertThat(agileRegionA.subscribers).hasSize(1);
        assertThat(forecastRegionA.subscribers()).hasSize(1);
    }

    @Test
    void failedRefreshAfterALoad_leavesTheAgilePricesAsTheyAre() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        List<PriceResult> priceResults = new ArrayList<>();
        service.start();
        service.subscribeToPrices(priceResults::add);
        clock.tick();
        Prices realPrices = prices("10:00", 1, 5.0);
        agileRegionA.publish(realPrices);
        clock.tick();

        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(1);
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        advanceToPoll(2);

        assertThat(priceResults).containsExactly(realPrices);
        assertThat(service.getPrices()).contains(realPrices);
        assertThat(agileRegionA.subscribers).describedAs("the delegate is kept through the failed refresh").hasSize(1);
    }

    @Test
    void failedRefreshAfterALoad_keepsTheIncompatibleTariff() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(TRACKER_TARIFF_A)));
        List<PriceResult> priceResults = new ArrayList<>();
        service.start();
        service.subscribeToPrices(priceResults::add);
        clock.tick();

        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(1);
        when(accountService.getAccount()).thenReturn(completedFuture(account(TRACKER_TARIFF_A)));
        advanceToPoll(2);

        assertThat(priceResults).containsExactly(new EnergyPriceService.Failure.IncompatibleTariff(TRACKER_TARIFF_A));
        assertThat(service.getPrices()).contains(new EnergyPriceService.Failure.IncompatibleTariff(TRACKER_TARIFF_A));
    }

    @Test
    void currentAgileAgreementWithAFutureOpenEndedOne_routesToTheAgileTariff() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, "2023-06-01T00:00:00Z", "2024-06-01T00:00:00Z"),
                createTariff(FLEXIBLE_TARIFF_CODE, "2024-06-01T00:00:00Z", null))));

        service.start();
        clock.tick();

        assertThat(agileRegionA.subscribers).hasSize(1);
        assertThat(flexibleRegionA.subscribers).describedAs("an agreement past FORWARD_WINDOW from now is not resolved").isEmpty();
    }

    @Test
    void currentOpenEndedFlexibleAgreement_routesToItsPublishedRates() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, "2023-01-01T00:00:00Z", "2023-12-01T00:00:00Z"),
                createTariff(FLEXIBLE_TARIFF_CODE, "2023-12-01T00:00:00Z", null))));
        List<PriceResult> priceResults = new ArrayList<>();

        service.start();
        service.subscribeToPrices(priceResults::add);
        clock.tick();
        Prices flexiblePrices = createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554);
        flexibleRegionA.publish(flexiblePrices);
        clock.tick();

        assertThat(priceResults).containsExactly(flexiblePrices);
        assertThat(agileRegionA.subscribers).isEmpty();
        assertThat(forecastRegionA.subscribers()).describedAs("no Agile agreement in the window, so no forecast").isEmpty();
    }

    @Test
    void priceSubscriberThatThrows_isReportedUnderTheDeliveryName() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(FLEXIBLE_TARIFF_CODE)));
        List<String> reportedTasks = captureReportedTasks();

        service.start();
        service.subscribeToPrices(_ -> {
            throw new IllegalStateException("subscriber bug");
        });
        clock.tick();
        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();

        assertThat(reportedTasks).containsExactly("Delivering the Octopus prices");
    }

    @Test
    void overlappingAgreements_rejoinAtTheEarliestBoundary() {
        Instant earlierEnd = Instant.parse("2024-01-01T11:00:00Z");
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                // starts after the Agile agreement starts and ends before the Agile agreement ends
                createTariff(FLEXIBLE_TARIFF_CODE, Instant.parse("2023-12-01T00:00:00Z"), earlierEnd))));
        service.start();
        clock.tick();
        assertThat(flexibleRegionA.subscribers).hasSize(1);

        clock.setTimeAndTick(earlierEnd);

        assertThat(flexibleRegionA.subscribers).describedAs("the flexible agreement has left the window").isEmpty();
    }

    @Test
    void accountWithNoMeterPoints_emitsAPriceRetrievalError() {
        // An empty account (no electricity meter points) has no agreement in force, so the service delivers a PriceRetrievalError.
        when(accountService.getAccount()).thenReturn(completedFuture(OctopusAccountData.builder().build()));

        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        assertThat(deliveries).singleElement().isInstanceOf(EnergyPriceService.Failure.PriceRetrievalError.class);
    }

    @Test
    void unsupportedTariff_emitsIncompatibleTariffAndClosesDelegates() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));

        service.start();
        clock.tick();
        assertThat(agileRegionA.subscribers).hasSize(1);

        List<PriceResult> deliveries = new ArrayList<>();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        deliveries.clear();

        // Next poll: the account is now on a tariff that cannot be priced.
        when(accountService.getAccount()).thenReturn(completedFuture(account(TRACKER_TARIFF_A)));
        advanceToPoll(1);

        assertThat(agileRegionA.subscribers).describedAs("Octopus subscription closed on IncompatibleTariff").isEmpty();
        assertThat(forecastRegionA.subscribers()).describedAs("forecast subscription closed on IncompatibleTariff").isEmpty();
        assertThat(deliveries).contains(new EnergyPriceService.Failure.IncompatibleTariff(TRACKER_TARIFF_A));
    }

    // ---- Joining agreements ----

    /// An account on Agile until [#SWITCH] and on Flexible, with no end date, from then on.
    @Test
    void agileThenFlexible_joinsTheTwoAtTheSwitch() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(FLEXIBLE_TARIFF_CODE, SWITCH, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        agileRegionA.publish(createFlatPrices(START, SLOTS_TO_SWITCH, 12.0));
        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();

        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> {
            assertThat(prices.profileStart()).isEqualTo(START);
            assertThat(prices.profileEnd()).isEqualTo(START.plus(FORWARD_WINDOW));
            assertThat(prices.profile().pricePerInterval().get(SLOTS_TO_SWITCH - 1)).isEqualTo(12.0);
            assertThat(prices.profile().pricePerInterval().get(SLOTS_TO_SWITCH)).isEqualTo(26.554);
            assertThat(prices.profile().idxOfPredictedPriceStart()).isEqualTo(FORWARD_WINDOW_SLOTS);
        });
        assertThat(forecastRegionA.subscribers()).describedAs("the Agile agreement is in the window").hasSize(1);
    }

    @Test
    void flexibleThenAgile_joinsTheTwoAtTheSwitch() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(FLEXIBLE_TARIFF_CODE, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(AGILE_TARIFF_A, SWITCH, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        agileRegionA.publish(createFlatPrices(START, 100, 12.0));
        clock.tick();

        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> {
            assertThat(prices.profile().pricePerInterval().get(SLOTS_TO_SWITCH - 1)).isEqualTo(26.554);
            assertThat(prices.profile().pricePerInterval().get(SLOTS_TO_SWITCH)).isEqualTo(12.0);
            assertThat(prices.profileEnd()).isEqualTo(START.plus(OctopusPriceSlots.SLOT_LENGTH.multipliedBy(100)));
        });
    }

    /// The Agile stretch takes the forecast after its actual prices; the Flexible stretch after the switch does not.
    @Test
    void forecast_isJoinedToTheAgileStretchOnly() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(FLEXIBLE_TARIFF_CODE, SWITCH, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        agileRegionA.publish(createFlatPrices(START, 10, 12.0));
        forecastRegionA.publish(createFlatPrices(START, 200, 30.0));
        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();

        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> {
            assertThat(prices.profile().pricePerInterval().get(9)).isEqualTo(12.0);
            assertThat(prices.profile().pricePerInterval().get(10)).isEqualTo(30.0);
            assertThat(prices.profile().pricePerInterval().get(SLOTS_TO_SWITCH)).isEqualTo(26.554);
            assertThat(prices.profile().idxOfPredictedPriceStart()).isEqualTo(10);
        });
    }

    @Test
    void supportedThenUnsupported_endsTheProfileAtTheSwitch_withNoRefreshExpected() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(FLEXIBLE_TARIFF_CODE, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(TRACKER_TARIFF_A, SWITCH, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        List<Instant> refreshTimes = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        service.subscribeToNextRefreshTime(refreshTimes::add);
        clock.tick();

        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();

        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> assertThat(prices.profileEnd()).isEqualTo(SWITCH));
        assertThat(refreshTimes).last().isEqualTo(EnergyPriceService.NO_REFRESH_EXPECTED);
    }

    @Test
    void laterStretchArrivingLate_extendsTheProfileWhenItComes() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(FLEXIBLE_TARIFF_CODE, SWITCH, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        List<Instant> refreshTimes = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        service.subscribeToNextRefreshTime(refreshTimes::add);
        clock.tick();

        agileRegionA.publish(createFlatPrices(START, SLOTS_TO_SWITCH, 12.0));
        flexibleRegionA.publishRefreshTime(Instant.parse("2024-01-01T18:00:00Z"));
        clock.tick();
        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> assertThat(prices.profileEnd()).isEqualTo(SWITCH));
        assertThat(refreshTimes).describedAs("the Flexible stretch owns the slot at the profile's end")
                                .last()
                                .isEqualTo(Instant.parse("2024-01-01T18:00:00Z"));

        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();
        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> assertThat(prices.profileEnd()).isAfter(SWITCH));
    }

    @Test
    void agreementBoundary_rejoinsWithoutWaitingForThePoll() {
        Instant switchAt = Instant.parse("2024-01-01T12:00:00Z");
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), switchAt),
                createTariff(FLEXIBLE_TARIFF_CODE, switchAt, null))));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        agileRegionA.publish(createFlatPrices(START, 4, 12.0));
        flexibleRegionA.publish(createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554));
        clock.tick();
        assertThat(forecastRegionA.subscribers()).hasSize(1);

        clock.setTimeAndTick(switchAt);

        assertThat(agileRegionA.subscribers).describedAs("the Agile agreement has left the window").isEmpty();
        assertThat(forecastRegionA.subscribers()).describedAs("no Agile agreement remains").isEmpty();
        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> {
            assertThat(prices.profileStart()).isEqualTo(switchAt);
            assertThat(prices.profile().pricePerInterval().getFirst()).isEqualTo(26.554);
        });
    }

    /// An agreement that starts past the forward window when the account is fetched is joined as soon as the window reaches it, well before the next poll,
    /// whether a switch between the agreements inside the window comes before or after that.
    ///
    /// @param switchAfterStart when the switch from the Flexible agreement to the first Agile one comes, after [#START]
    @ParameterizedTest
    @ValueSource(ints = {2, 6})
    void agreementEnteringTheWindow_isJoinedWithoutWaitingForThePoll(int switchAfterStart) {
        Instant laterAgileStart = START.plus(FORWARD_WINDOW).plus(Duration.ofHours(4));
        Instant switchToAgile = START.plus(Duration.ofHours(switchAfterStart));
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(FLEXIBLE_TARIFF_CODE, Instant.parse("2023-06-01T00:00:00Z"), switchToAgile),
                createTariff(AGILE_TARIFF_B, switchToAgile, laterAgileStart),
                createTariff(AGILE_TARIFF_A, laterAgileStart, null))));
        List<TariffTimeline> timelines = new ArrayList<>();
        service.start();
        service.subscribeToTariffTimeline(timelines::add);
        clock.tick();
        assertThat(agileRegionA.subscribers).describedAs("the later Agile agreement starts past the window").isEmpty();

        clock.setTimeAndTick(laterAgileStart.minus(FORWARD_WINDOW).plus(OctopusPriceSlots.SLOT_LENGTH));

        assertThat(agileRegionA.subscribers).hasSize(1);
        TariffPeriod laterAgilePeriod = createPeriod(laterAgileStart, null, AGILE_NAME, TariffPricing.DYNAMIC, false);
        assertThat(timelines).last().satisfies(timeline -> assertThat(timeline.periods()).last().isEqualTo(laterAgilePeriod));
    }

    @Test
    void failedResolution_publishesARetrievalError_andIsRetried() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(FLEXIBLE_TARIFF_CODE)));
        when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE)).thenReturn(failedFuture(new RuntimeException("products endpoint is down")))
                                                            .thenReturn(createPricedSource(flexibleRegionA, TariffPricing.PUBLISHED, false, FLEXIBLE_NAME));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        assertThat(deliveries).singleElement().isInstanceOfSatisfying(EnergyPriceService.Failure.PriceRetrievalError.class,
                                                                      error -> assertThat(error.cause()).hasMessage("products endpoint is down"));

        clock.advanceTimeAndTick(FAILURE_RETRY_DELAY);
        Prices flexiblePrices = createFlatPrices(START, FORWARD_WINDOW_SLOTS, 26.554);
        flexibleRegionA.publish(flexiblePrices);
        clock.tick();

        assertThat(deliveries).last().isEqualTo(flexiblePrices);
    }

    @Test
    void timeline_describesEveryAgreementInTheWindow_andComesBeforeThePrices() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(IOG_TARIFF_CODE, SWITCH, null))));
        List<Object> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToTariffTimeline(deliveries::add);
        service.subscribeToPrices(deliveries::add);
        agileRegionA.publish(createFlatPrices(START, SLOTS_TO_SWITCH, 12.0));
        clock.tick();

        assertThat(deliveries).satisfiesExactly(
                first -> assertThat(first).isEqualTo(new TariffTimeline(ImmutableList.of(
                        createPeriod(Instant.parse("2023-06-01T00:00:00Z"), SWITCH, AGILE_NAME, TariffPricing.DYNAMIC, false),
                        createPeriod(SWITCH, null, IOG_NAME, TariffPricing.PUBLISHED, true)))),
                second -> assertThat(second).isInstanceOf(Prices.class));
    }

    // ---- Account details ----

    @Test
    void beforeFirstPoll_noAccountDetailsDelivered() {
        // No clock tick, so the scheduled poll has not run yet — a new subscriber sees nothing (there is no Loading state).
        List<AccountFetchResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(deliveries::add);

        assertThat(deliveries).isEmpty();
    }

    @Test
    void successfulPoll_publishesLoadedAccountDetails() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));

        List<AccountFetchResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(deliveries::add);
        clock.tick();

        assertThat(deliveries).contains(createLoadedResult(AGILE_TARIFF_A));
    }

    @Test
    void failedPoll_publishesFailedAccountDetails() {
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<AccountFetchResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(deliveries::add);
        clock.tick();

        assertThat(deliveries).last().isInstanceOfSatisfying(AccountFetchResult.Failed.class,
                                                             failed -> assertThat(failed.cause()).hasMessageContaining("octopus is down"));
    }

    @Test
    void consecutiveIdenticalFailures_publishOneFailedAccountDetail() {
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<AccountFetchResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(deliveries::add);
        clock.tick();

        // Next poll: same outage, identical exception text → deduplicated, not re-published.
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(1);

        assertThat(deliveries).filteredOn(result -> result instanceof AccountFetchResult.Failed).hasSize(1);
    }

    @Test
    void failureAfterSuccess_publishesNothing() {
        when(accountService.getAccount()).thenReturn(failure("octopus is down"));

        List<AccountFetchResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(deliveries::add);
        clock.tick();

        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        advanceToPoll(1);

        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(2);

        assertThat(deliveries).satisfiesExactly(first -> assertThat(first).isInstanceOf(AccountFetchResult.Failed.class),
                                                second -> assertThat(second).isEqualTo(createLoadedResult(AGILE_TARIFF_A)));
    }

    @Test
    void failedAttemptBeforeALoad_publishesFailedAndARetrievalError() {
        // The retry ends in a later wave than the failed attempt, as it does after a real backoff.
        var retry = new CompletableFuture<OctopusAccountData>();
        when(accountService.getAccount()).thenReturn(failure("octopus is down"), retry);

        Deliveries deliveries = startRetryingService();
        retry.complete(account(AGILE_TARIFF_A));
        clock.tick();

        assertThat(deliveries.accountResults()).satisfiesExactly(first -> assertThat(first).isInstanceOf(AccountFetchResult.Failed.class),
                                                                 second -> assertThat(second).isEqualTo(createLoadedResult(AGILE_TARIFF_A)));
        assertThat(deliveries.priceResults()).singleElement().isInstanceOf(EnergyPriceService.Failure.PriceRetrievalError.class);
    }

    @Test
    void failedAttemptAfterALoad_publishesNothing() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)),
                                                     failure("octopus is down"),
                                                     completedFuture(account(AGILE_TARIFF_A)));

        Deliveries deliveries = startRetryingService();
        advanceToPoll(1);

        assertThat(deliveries.accountResults()).containsExactly(createLoadedResult(AGILE_TARIFF_A), createLoadedResult(AGILE_TARIFF_A));
        assertThat(deliveries.priceResults()).isEmpty();
    }

    /// A bug while the fetched account is routed panics the graph: the panic is reported, and the failed wave publishes nothing. No account had loaded, so
    /// the rebuilt graph fetches the account again only once [OctopusPriceSlots#FAILURE_RETRY_DELAY] has passed since the first fetch, and then routes it.
    @Test
    void bugWhileRoutingTheAccount_panicsReportsAndRebuilds() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(tariffRegistry.forTariff(AGILE_TARIFF_A)).thenThrow(new IllegalStateException("routing bug"))
                                                      .thenReturn(createPricedSource(agileRegionA, TariffPricing.DYNAMIC, false, AGILE_NAME));
        List<String> reportedTasks = captureReportedTasks();
        List<PriceResult> priceResults = new ArrayList<>();
        List<AccountFetchResult> accountResults = new ArrayList<>();
        service.start();
        service.subscribeToPrices(priceResults::add);
        service.subscribeToAccountDetails(accountResults::add);
        clock.tick();

        assertThat(reportedTasks).containsExactly(GRAPH_TASK_NAME);
        assertThat(priceResults).isEmpty();
        assertThat(accountResults).isEmpty();

        clock.advanceTimeAndTick(REBUILD_WAIT);
        verify(accountService, times(1)).getAccount();

        clock.setTimeAndTick(START.plus(FAILURE_RETRY_DELAY));
        verify(accountService, times(2)).getAccount();
        assertThat(agileRegionA.subscribers).hasSize(1);
        assertThat(accountResults).containsExactly(createLoadedResult(AGILE_TARIFF_A));
    }

    @Test
    void rebuildAfterAPanic_withUnchangedInputs_deliversNothing() {
        List<String> reportedTasks = captureReportedTasks();
        Deliveries deliveries = startShortPollingServiceWithAgileAPricesAndAForecast();
        List<PriceResult> priceResultsBeforePanic = List.copyOf(deliveries.priceResults());
        List<AccountFetchResult> accountResultsBeforePanic = List.copyOf(deliveries.accountResults());

        panicAtTheSecondPollAndRebuild();

        assertThat(reportedTasks).containsExactly(GRAPH_TASK_NAME);
        assertThat(deliveries.priceResults()).isEqualTo(priceResultsBeforePanic);
        assertThat(deliveries.accountResults()).isEqualTo(accountResultsBeforePanic);
        assertThat(agileRegionA.subscribers).describedAs("the rebuilt graph's subscription alone").hasSize(1);
        assertThat(forecastRegionA.subscribers()).describedAs("the rebuilt graph's subscription alone").hasSize(1);
    }

    @Test
    void rebuildAfterAPanic_issuesNoAccountFetchBeforeThePollIsDue() {
        startShortPollingServiceWithAgileAPricesAndAForecast();
        panicAtTheSecondPollAndRebuild();

        clock.setTimeAndTick(thirdShortPoll().minusNanos(1));
        verify(accountService, times(1)).getAccount();

        clock.setTimeAndTick(thirdShortPoll());
        verify(accountService, times(2)).getAccount();
    }

    @Test
    void rebuildAfterAPanic_keepsTheLoadedAccount_soAFailedFetchPublishesNothing() {
        Deliveries deliveries = startShortPollingServiceWithAgileAPricesAndAForecast();
        List<PriceResult> priceResultsBeforePanic = List.copyOf(deliveries.priceResults());
        panicAtTheSecondPollAndRebuild();
        doReturn(failure("octopus is down")).when(accountService).getAccount();

        clock.setTimeAndTick(thirdShortPoll());

        verify(accountService, times(2)).getAccount();
        assertThat(deliveries.priceResults()).isEqualTo(priceResultsBeforePanic);
        assertThat(deliveries.accountResults()).containsExactly(createLoadedResult(AGILE_TARIFF_A));
    }

    @Test
    void rebuildAfterAPanic_resolvesAFailedTariffOnceTheRetryDelayHasPassed() {
        when(tariffRegistry.forTariff(AGILE_TARIFF_A)).thenReturn(failedFuture(new RuntimeException("product details are down")))
                                                      .thenReturn(createPricedSource(agileRegionA, TariffPricing.DYNAMIC, false, AGILE_NAME));
        startShortPollingServiceWithAgileAPricesAndAForecast();
        panicAtTheSecondPollAndRebuild();

        clock.setTimeAndTick(START.plus(FAILURE_RETRY_DELAY).minusNanos(1));
        verify(tariffRegistry, times(1)).forTariff(AGILE_TARIFF_A);

        clock.setTimeAndTick(START.plus(FAILURE_RETRY_DELAY));
        verify(tariffRegistry, times(2)).forTariff(AGILE_TARIFF_A);
        assertThat(agileRegionA.subscribers).hasSize(1);
    }

    @Test
    void accountWithNoCurrentAgreement_keepsTheSupplyIdentifiersOutOfTheFailureAndTheLog() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, "2020-01-01T00:00:00Z", "2021-01-01T00:00:00Z"))));
        List<PriceResult> priceResults = new ArrayList<>();

        // Captures the log of every class in the package of OctopusEnergyProviderService, which includes the state that each node logs at DEBUG.
        try (LogCapture log = LogCapture.capture(OctopusEnergyProviderService.class.getPackageName(), Level.DEBUG)) {
            service.start();
            service.subscribeToPrices(priceResults::add);
            clock.tick();

            assertThat(priceResults).singleElement().isInstanceOfSatisfying(EnergyPriceService.Failure.PriceRetrievalError.class, error -> {
                assertThat(getCausalChain(error.cause())).extracting(Throwable::toString)
                                                         .allSatisfy(message -> assertThat(message).doesNotContain(MPAN, METER_SERIAL));
            });
            assertThat(log.lines().stream().flatMap(LogCapture.CapturedLine::text))
                    .isNotEmpty()
                    .allSatisfy(text -> assertThat(text).doesNotContain(MPAN, METER_SERIAL));
        }
    }

    @Test
    void pollRetry_retriesAFailedFetchButNotAnUnparseableResponse() {
        assertThat(OctopusEnergyProviderService.isRetryablePollFailure(new RuntimeException(new IOException("connection reset")))).isTrue();
        assertThat(OctopusEnergyProviderService.isRetryablePollFailure(
                new RuntimeException("Failed parsing response of 910 chars", new JsonParseException(null, "Unexpected character")))).isFalse();
    }

    @Test
    void successAfterAFailedRefresh_publishesLoaded() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        List<AccountFetchResult> accountResults = new ArrayList<>();
        service.start();
        service.subscribeToAccountDetails(accountResults::add);
        clock.tick();

        when(accountService.getAccount()).thenReturn(failure("octopus is down"));
        advanceToPoll(1);
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        advanceToPoll(2);

        assertThat(accountResults).containsExactly(createLoadedResult(AGILE_TARIFF_A), createLoadedResult(AGILE_TARIFF_A));
    }

    @Test
    void accountDetails_redactTheMpanAndMeterSerials() {
        OctopusAccountDetails details = createAccountDetails(AGILE_TARIFF_A);

        assertThat(List.of(details.meterPoints().getFirst().toString(), new AccountFetchResult.Loaded(details).toString()))
                .allSatisfy(text -> assertThat(text).doesNotContain(MPAN, METER_SERIAL));
    }

    @Test
    void subscribeToAuthState_delegatesToAccountService() {
        Consumer<AuthState> consumer = _ -> {};
        Closeable subscription = () -> {};
        when(accountService.subscribeToAuthState(consumer)).thenReturn(subscription);

        service.start();
        Closeable result = service.subscribeToAuthState(consumer);

        assertThat(result).isSameAs(subscription);
        verify(accountService).subscribeToAuthState(consumer);
    }

    // ---- Lifecycle ----

    @Test
    void pollWhilePreviousFetchIsInFlight_isSkipped() {
        CompletableFuture<OctopusAccountData> firstFetch = new CompletableFuture<>();
        when(accountService.getAccount()).thenReturn(firstFetch, completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();

        advanceToPoll(1);
        verify(accountService, times(1)).getAccount();

        firstFetch.complete(account(AGILE_TARIFF_A));
        clock.tick();
        advanceToPoll(2);
        verify(accountService, times(2)).getAccount();
    }

    @Test
    void resolutionStillRunning_isNotStartedAgain_andIsIgnoredOnceTheTariffHasLeftTheWindow() {
        CompletableFuture<TariffPriceSource> pendingResolution = new CompletableFuture<>();
        when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE)).thenReturn(pendingResolution);
        when(accountService.getAccount()).thenReturn(completedFuture(account(FLEXIBLE_TARIFF_CODE)),
                                                     completedFuture(account(FLEXIBLE_TARIFF_CODE)),
                                                     completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();

        advanceToPoll(1);
        verify(tariffRegistry, times(1)).forTariff(FLEXIBLE_TARIFF_CODE);

        advanceToPoll(2);
        pendingResolution.complete(new TariffPriceSource.Priced(flexibleRegionA, TariffPricing.PUBLISHED, false, FLEXIBLE_NAME));
        clock.tick();

        assertThat(flexibleRegionA.subscribers).isEmpty();
        assertThat(agileRegionA.subscribers).hasSize(1);
    }

    @Test
    void twoFailedResolutions_areRetriedTogether() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(FLEXIBLE_TARIFF_CODE, SWITCH, null))));
        when(tariffRegistry.forTariff(AGILE_TARIFF_A)).thenReturn(failedFuture(new RuntimeException("down")),
                                                                  createPricedSource(agileRegionA, TariffPricing.DYNAMIC, false, AGILE_NAME));
        when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE)).thenReturn(failedFuture(new RuntimeException("down")),
                                                                        createPricedSource(flexibleRegionA, TariffPricing.PUBLISHED, false, FLEXIBLE_NAME));
        service.start();
        clock.tick();

        clock.advanceTimeAndTick(FAILURE_RETRY_DELAY);

        verify(tariffRegistry, times(2)).forTariff(AGILE_TARIFF_A);
        verify(tariffRegistry, times(2)).forTariff(FLEXIBLE_TARIFF_CODE);
        assertThat(agileRegionA.subscribers).hasSize(1);
        assertThat(flexibleRegionA.subscribers).hasSize(1);
    }

    @Test
    void updateFromATariffThatLeftTheWindow_isIgnored() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)), completedFuture(account(FLEXIBLE_TARIFF_CODE)));
        List<PriceResult> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToPrices(deliveries::add);
        clock.tick();
        Consumer<PriceResult> staleSubscriber = agileRegionA.subscribers.getFirst();
        advanceToPoll(1);
        deliveries.clear();

        staleSubscriber.accept(createFlatPrices(START, 4, 99.0));
        clock.tick();

        assertThat(deliveries).isEmpty();
    }

    @Test
    void currentPrices_waitForTheTimeline_whileALaterTariffIsUnresolved() {
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), SWITCH),
                createTariff(FLEXIBLE_TARIFF_CODE, SWITCH, null))));
        when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE)).thenReturn(failedFuture(new RuntimeException("down")),
                                                                        createPricedSource(flexibleRegionA, TariffPricing.PUBLISHED, false, FLEXIBLE_NAME));
        List<Object> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToTariffTimeline(deliveries::add);
        service.subscribeToPrices(deliveries::add);
        clock.tick();

        agileRegionA.publish(createFlatPrices(START, SLOTS_TO_SWITCH, 12.0));
        clock.tick();
        assertThat(deliveries).describedAs("no timeline while the Flexible tariff is unresolved, so no prices either").isEmpty();

        clock.advanceTimeAndTick(FAILURE_RETRY_DELAY);
        assertThat(deliveries).satisfiesExactly(first -> assertThat(first).isInstanceOf(TariffTimeline.class),
                                                second -> assertThat(second).isInstanceOf(Prices.class));
    }

    @Test
    void pricesAfterATimeline_keepFlowing_whileALaterAgreementEntersTheWindowWithAnUnresolvedTariff() {
        Instant flexibleStart = START.plus(FORWARD_WINDOW).plus(Duration.ofHours(4));
        when(accountService.getAccount()).thenReturn(completedFuture(createAccountWithAgreements(
                createTariff(AGILE_TARIFF_A, Instant.parse("2023-06-01T00:00:00Z"), flexibleStart),
                createTariff(FLEXIBLE_TARIFF_CODE, flexibleStart, null))));
        when(tariffRegistry.forTariff(FLEXIBLE_TARIFF_CODE)).thenReturn(failedFuture(new RuntimeException("down")));
        List<Object> deliveries = new ArrayList<>();
        service.start();
        service.subscribeToTariffTimeline(deliveries::add);
        service.subscribeToPrices(deliveries::add);
        agileRegionA.publish(createFlatPrices(START, 2 * FORWARD_WINDOW_SLOTS, 12.0));
        clock.tick();
        assertThat(deliveries).satisfiesExactly(first -> assertThat(first).isInstanceOf(TariffTimeline.class),
                                                second -> assertThat(second).isInstanceOf(Prices.class));

        clock.setTimeAndTick(flexibleStart.minus(FORWARD_WINDOW).plus(OctopusPriceSlots.SLOT_LENGTH));
        agileRegionA.publish(createFlatPrices(START, 2 * FORWARD_WINDOW_SLOTS, 13.0));
        clock.tick();

        verify(tariffRegistry, atLeastOnce()).forTariff(FLEXIBLE_TARIFF_CODE);
        assertThat(deliveries).last().isInstanceOfSatisfying(Prices.class, prices -> assertThat(prices.profile().pricePerInterval()).containsOnly(13.0));
    }

    @Test
    void stop_closesTheSubscriptionsAndTheAccountOnTheExecutor() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();
        assertThat(agileRegionA.subscribers).hasSize(1);

        service.stop();
        assertThat(agileRegionA.subscribers).describedAs("the teardown waits for the executor").hasSize(1);
        clock.tick();

        assertThat(agileRegionA.subscribers).isEmpty();
        assertThat(agileRegionA.refreshTimeSubscribers).isEmpty();
        assertThat(forecastRegionA.subscribers()).isEmpty();
        verify(accountService).close();
    }

    /// A stopped service makes no further call on Octopus with the user's API key: stopping cancels an account fetch that is still retrying, which ends its
    /// retries.
    @Test
    void stopWhileTheAccountFetchIsRetrying_cancelsTheFetch() {
        var retryingFetch = new CompletableFuture<OctopusAccountData>();
        service = createService(clock.createSingleThreadedSchedulingExecutor("provider"), new RetryableOperationExecutor() {
            // the service under test calls this only for its account fetch, whose T is OctopusAccountData
            @SuppressWarnings("unchecked")
            @Override
            public <T> CompletableFuture<T> withBackOffAndRetry(String operationName,
                                                                Supplier<? extends CompletableFuture<T>> action,
                                                                BiConsumer<Long, Throwable> backoffEventConsumer) {
                return (CompletableFuture<T>) retryingFetch;
            }
        });
        service.start();
        clock.tick();

        service.stop();
        assertThat(retryingFetch).describedAs("the teardown waits for the executor").isNotDone();
        clock.tick();

        assertThat(retryingFetch).isCancelled();
    }

    @Test
    void getPrices_onAStoppedService_returnsEmpty() {
        startWithAgileAPricesAndARefreshTime();
        assertThat(service.getPrices()).isPresent();

        service.stop();
        clock.tick();

        assertThat(service.getPrices()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void subscriptionToAStoppedService_deliversNothing_andClosesQuietly(String methodName, StreamSubscriber subscriber) {
        startWithAgileAPricesAndARefreshTime();
        service.stop();
        clock.tick();
        List<Object> deliveries = new ArrayList<>();

        Closeable subscription = subscriber.subscribe(service, deliveries);
        clock.tick();
        subscription.close();

        assertThat(deliveries).isEmpty();
    }

    static Stream<Arguments> subscriptionToAStoppedService_deliversNothing_andClosesQuietly() {
        return Stream.of(
                arguments("subscribeToPrices", subscriber((service, deliveries) -> service.subscribeToPrices(deliveries::add))),
                arguments("subscribeToNextRefreshTime", subscriber((service, deliveries) -> service.subscribeToNextRefreshTime(deliveries::add))),
                arguments("subscribeToTariffTimeline", subscriber((service, deliveries) -> service.subscribeToTariffTimeline(deliveries::add))),
                arguments("subscribeToAuthState", subscriber((service, deliveries) -> service.subscribeToAuthState(deliveries::add))),
                arguments("subscribeToAccountDetails", subscriber((service, deliveries) -> service.subscribeToAccountDetails(deliveries::add))));
    }

    @Test
    void queryCostedConsumption_passesTheRangeThrough() {
        Instant from = Instant.parse("2026-12-03T00:00:00Z");
        Instant lastSlotStart = Instant.parse("2026-12-03T23:30:00Z");
        CompletableFuture<List<CostedReading>> readings = completedFuture(List.of());
        when(accountService.getCostedConsumption(MPAN, from, lastSlotStart)).thenReturn(readings);
        startWithAgileAPricesAndARefreshTime();

        assertThat(service.queryCostedConsumption(MPAN, from, lastSlotStart)).isSameAs(readings);
    }

    @Test
    void queryLatestCostedReading_pricedReadingInTheTail_readsOnlyTheTail() {
        startWithAgileAPricesAndARefreshTime();
        CostedReading reading = createCostedReading(COSTED_READING_UNTIL.minus(Duration.ofHours(1)));
        when(accountService.getLatestCostedReading(MPAN, costedReadingTailStart(), COSTED_READING_UNTIL)).thenReturn(completedFuture(Optional.of(reading)));

        CompletableFuture<Optional<CostedReading>> result = service.queryLatestCostedReading(MPAN, COSTED_READING_SINCE, COSTED_READING_UNTIL);
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(Optional.of(reading));
        verify(accountService, never()).getLatestCostedReading(MPAN, COSTED_READING_SINCE, costedReadingTailStart());
    }

    @Test
    void queryLatestCostedReading_nothingPricedInTheTail_readsTheRestOfTheRange() {
        startWithAgileAPricesAndARefreshTime();
        CostedReading reading = createCostedReading(COSTED_READING_SINCE.plus(Duration.ofHours(1)));
        when(accountService.getLatestCostedReading(MPAN, costedReadingTailStart(), COSTED_READING_UNTIL)).thenReturn(completedFuture(Optional.empty()));
        when(accountService.getLatestCostedReading(MPAN, COSTED_READING_SINCE, costedReadingTailStart())).thenReturn(completedFuture(Optional.of(reading)));

        CompletableFuture<Optional<CostedReading>> result = service.queryLatestCostedReading(MPAN, COSTED_READING_SINCE, COSTED_READING_UNTIL);
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(Optional.of(reading));
    }

    @Test
    void queryLatestCostedReading_restartedWhileTheTailIsRead_readsTheRestFromTheAccountServiceThatReadTheTail(
            @Mock OctopusAccountService laterAccountService) {
        when(octopusEnergy.account(ACCOUNT_ID, API_KEY)).thenReturn(accountService, laterAccountService);
        var tailReading = new CompletableFuture<Optional<CostedReading>>();
        when(accountService.getLatestCostedReading(MPAN, costedReadingTailStart(), COSTED_READING_UNTIL)).thenReturn(tailReading);
        CostedReading reading = createCostedReading(COSTED_READING_SINCE.plus(Duration.ofHours(1)));
        when(accountService.getLatestCostedReading(MPAN, COSTED_READING_SINCE, costedReadingTailStart())).thenReturn(completedFuture(Optional.of(reading)));
        startWithAgileAPricesAndARefreshTime();

        CompletableFuture<Optional<CostedReading>> result = service.queryLatestCostedReading(MPAN, COSTED_READING_SINCE, COSTED_READING_UNTIL);
        service.stop();
        clock.tick();
        service.start();
        clock.tick();
        tailReading.complete(Optional.empty());
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(Optional.of(reading));
        verify(octopusEnergy, times(2)).account(ACCOUNT_ID, API_KEY);
        verify(laterAccountService, never()).getLatestCostedReading(any(), any(), any());
    }

    @Test
    void queryLatestCostedReading_rangeShorterThanTheTail_readsTheRangeOnce() {
        startWithAgileAPricesAndARefreshTime();
        Instant since = COSTED_READING_UNTIL.minus(OctopusEnergyProviderService.COSTED_READING_TAIL_LENGTH.dividedBy(2));
        CompletableFuture<Optional<CostedReading>> reading = completedFuture(Optional.empty());
        when(accountService.getLatestCostedReading(MPAN, since, COSTED_READING_UNTIL)).thenReturn(reading);

        assertThat(service.queryLatestCostedReading(MPAN, since, COSTED_READING_UNTIL)).isSameAs(reading);
        verify(accountService, times(1)).getLatestCostedReading(eq(MPAN), any(), any());
    }

    @Test
    void queryLatestCostedReading_tailFails_failsWithoutReadingTheRestOfTheRange() {
        startWithAgileAPricesAndARefreshTime();
        RuntimeException failure = new RuntimeException("Octopus failed");
        when(accountService.getLatestCostedReading(MPAN, costedReadingTailStart(), COSTED_READING_UNTIL)).thenReturn(failedFuture(failure));

        CompletableFuture<Optional<CostedReading>> result = service.queryLatestCostedReading(MPAN, COSTED_READING_SINCE, COSTED_READING_UNTIL);
        clock.tick();

        assertThat(result).failsWithin(Duration.ZERO).withThrowableThat().havingRootCause().isSameAs(failure);
        verify(accountService, never()).getLatestCostedReading(MPAN, COSTED_READING_SINCE, costedReadingTailStart());
    }

    @Test
    void queryLatestCostedReading_sinceNotBeforeUntil_throws() {
        startWithAgileAPricesAndARefreshTime();

        assertThatThrownBy(() -> service.queryLatestCostedReading(MPAN, COSTED_READING_UNTIL, COSTED_READING_UNTIL))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Instant costedReadingTailStart() {
        return COSTED_READING_UNTIL.minus(OctopusEnergyProviderService.COSTED_READING_TAIL_LENGTH);
    }

    private static CostedReading createCostedReading(Instant start) {
        return CostedReading.builder()
                            .setStart(start)
                            .setEnd(start.plus(Duration.ofMinutes(30)))
                            .setKWh(1.0)
                            .addLines(CostLine.builder()
                                              .setConsumer(CostLineConsumer.EV)
                                              .setLabel("EV Low Rate")
                                              .setKWh(1.0)
                                              .setUnitPricePence(9.9)
                                              .build())
                            .build();
    }

    @Test
    void callBeforeTheFirstStart_throws() {
        assertThatThrownBy(() -> service.subscribeToPrices(_ -> {})).isInstanceOf(IllegalStateException.class).hasMessageEndingWith("is not started");
        assertThatThrownBy(() -> service.getPrices()).isInstanceOf(IllegalStateException.class).hasMessageEndingWith("is not started");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void queryOfAStoppedService_neverCompletes(String methodName, Function<OctopusEnergyProviderService, CompletableFuture<?>> query) {
        startWithAgileAPricesAndARefreshTime();
        service.stop();
        clock.tick();

        CompletableFuture<?> result = query.apply(service);
        clock.tick();

        assertThat(result).isNotDone();
    }

    static Stream<Arguments> queryOfAStoppedService_neverCompletes() {
        Instant day = Instant.parse("2024-01-01T00:00:00Z");
        return Stream.of(arguments("queryConsumption", query(service -> service.queryConsumption("user-1", MPAN, METER_SERIAL, day, day))),
                         arguments("queryUnitPrices", query(service -> service.queryUnitPrices(AGILE_PRODUCT, AGILE_TARIFF_A, day, day))),
                         arguments("queryStandingCharges", query(service -> service.queryStandingCharges(AGILE_PRODUCT, AGILE_TARIFF_A, day, day))),
                         arguments("queryProducts", query(service -> service.queryProducts(day))),
                         arguments("queryProductDetails", query(service -> service.queryProductDetails(AGILE_PRODUCT))),
                         arguments("queryCostedConsumption", query(service -> service.queryCostedConsumption(MPAN, day, day))),
                         arguments("queryLatestCostedReading", query(service -> service.queryLatestCostedReading(MPAN, day, day.plus(Duration.ofDays(1))))),
                         arguments("latestConsumptionInstant", query(service -> service.latestConsumptionInstant(MPAN, METER_SERIAL))));
    }

    /// Starts the service on [#AGILE_TARIFF_A], and has that tariff's price service publish prices and a refresh time, so that every value that the service
    /// publishes is present.
    private void startWithAgileAPricesAndARefreshTime() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        service.start();
        clock.tick();
        agileRegionA.publish(prices("10:00", 1, 5.0));
        agileRegionA.publishRefreshTime(Instant.parse("2024-01-02T16:00:00Z"));
        clock.tick();
    }

    private static StreamSubscriber subscriber(StreamSubscriber subscriber) {
        return subscriber;
    }

    private static Function<OctopusEnergyProviderService, CompletableFuture<?>> query(Function<OctopusEnergyProviderService, CompletableFuture<?>> query) {
        return query;
    }

    // ---- Caching invariant: a second query over the same historical range is served from the cache, not re-fetched from Octopus ----

    @Test
    void queryUnitPrices_secondReadOfSameRange_doesNotRefetchFromConnector() {
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-01T00:30:00Z");   // two half-hour slots
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(octopusEnergy.getProductDetails(AGILE_PRODUCT))
                .thenReturn(completedFuture(createProductDetails(AGILE_PRODUCT, AGILE_NAME, false, createVariants(AGILE_TARIFF_A), ImmutableMap.of())));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getStandardUnitRates(eq(AGILE_PRODUCT), eq(AGILE_TARIFF_A), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2024-01-01T00:00:00Z", "2024-01-01T00:30:00Z", 14.0),
                                                    rate("2024-01-01T00:30:00Z", "2024-01-01T01:00:00Z", 15.0))));
        service.start();

        readTwice(() -> service.queryUnitPrices(AGILE_PRODUCT, AGILE_TARIFF_A, from, to));

        verify(octopusEnergy, times(1)).getProductDetails(AGILE_PRODUCT);
        verify(regionService, times(1)).getStandardUnitRates(any(), any(), any(), any());
    }

    static Stream<Arguments> queryUnitPrices_dayAndNightTariff_pricesTheNightSlotsAtTheNightRate() {
        return Stream.of(arguments(createProductDetails(IOG_PRODUCT_CODE, IOG_NAME, false, ImmutableMap.of(), createVariants(IOG_TARIFF_CODE)),
                                   IOG_TARIFF_CODE,
                                   Instant.parse("2023-12-31T23:00:00Z"),
                                   Instant.parse("2024-01-01T05:30:00Z"),
                                   14),
                         arguments(createFlexibleProductDetails(),
                                   ECONOMY_7_TARIFF_CODE,
                                   Instant.parse("2024-01-01T00:00:00Z"),
                                   Instant.parse("2024-01-01T07:30:00Z"),
                                   16));
    }

    /// `firstDaySlot` and `lastDaySlot` are the day slots either side of the night window.
    @ParameterizedTest
    @MethodSource
    void queryUnitPrices_dayAndNightTariff_pricesTheNightSlotsAtTheNightRate(ProductDetails details,
                                                                             String tariffCode,
                                                                             Instant firstDaySlot,
                                                                             Instant lastDaySlot,
                                                                             int slotCount) {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(octopusEnergy.getProductDetails(details.code())).thenReturn(completedFuture(details));
        stubDayAndNightRates(details.code(), tariffCode);
        service.start();

        assertThat(queryUnitPrices(details.code(), tariffCode, firstDaySlot, lastDaySlot))
                .isInstanceOfSatisfying(TariffUnitPrices.Published.class, published -> assertThat(published.pricesBySlot())
                        .hasSize(slotCount)
                        .containsEntry(firstDaySlot, DAY_PRICE)
                        .containsEntry(firstDaySlot.plus(OctopusPriceSlots.SLOT_LENGTH), NIGHT_PRICE)
                        .containsEntry(lastDaySlot.minus(OctopusPriceSlots.SLOT_LENGTH), NIGHT_PRICE)
                        .containsEntry(lastDaySlot, DAY_PRICE));
    }

    /// Neither a range before now nor a range after now is published: the product's tariff groups decide whether the rates can be read.
    @ParameterizedTest
    @CsvSource({"2024-01-01T00:00:00Z, 2024-01-01T00:30:00Z", "2024-01-02T00:00:00Z, 2024-01-02T00:30:00Z"})
    void queryUnitPrices_unlistedTariff_isNotPublished(Instant from, Instant to) {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(octopusEnergy.getProductDetails(FLEXIBLE_PRODUCT_CODE))
                .thenReturn(completedFuture(createProductDetails(FLEXIBLE_PRODUCT_CODE,
                                                                 FLEXIBLE_NAME,
                                                                 false,
                                                                 createVariants(FLEXIBLE_TARIFF_CODE),
                                                                 ImmutableMap.of())));
        service.start();

        assertThat(queryUnitPrices(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE, from, to)).isSameAs(TariffUnitPrices.NotPublished.INSTANCE);
    }

    @Test
    void queryUnitPrices_failedProductDetailsFetch_failsTheQuery() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(octopusEnergy.getProductDetails(FLEXIBLE_PRODUCT_CODE)).thenReturn(failedFuture(new RuntimeException("products endpoint is down")));
        service.start();

        CompletableFuture<TariffUnitPrices> unitPrices = service.queryUnitPrices(FLEXIBLE_PRODUCT_CODE,
                                                                                 FLEXIBLE_TARIFF_CODE,
                                                                                 Instant.parse("2024-01-01T00:00:00Z"),
                                                                                 Instant.parse("2024-01-01T00:30:00Z"));
        clock.tick();

        assertThat(unitPrices).isCompletedExceptionally();
    }

    private TariffUnitPrices queryUnitPrices(String productCode, String tariffCode, Instant from, Instant to) {
        CompletableFuture<TariffUnitPrices> unitPrices = service.queryUnitPrices(productCode, tariffCode, from, to);
        clock.tick();
        assertThat(unitPrices).succeedsWithin(Duration.ZERO);
        return unitPrices.getNow(null);
    }

    private void stubDayAndNightRates(String productCode, String tariffCode) {
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getDayUnitRates(eq(productCode), eq(tariffCode), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2023-10-01T00:00:00Z", DAY_PRICE))));
        when(regionService.getNightUnitRates(eq(productCode), eq(tariffCode), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2023-10-01T00:00:00Z", NIGHT_PRICE))));
    }

    @Test
    void queryStandingCharges_secondReadOfSameRange_doesNotRefetchFromConnector() {
        Instant day = Instant.parse("2024-01-01T00:00:00Z");   // daily resolution: one day slot
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getStandingCharges(eq(AGILE_PRODUCT), eq(AGILE_TARIFF_A), any(), any()))
                .thenReturn(completedFuture(List.of(standingCharge("2024-01-01T00:00:00Z", "2024-01-02T00:00:00Z", 47.25))));
        service.start();

        readTwice(() -> service.queryStandingCharges(AGILE_PRODUCT, AGILE_TARIFF_A, day, day));

        verify(regionService, times(1)).getStandingCharges(any(), any(), any(), any());
    }

    @Test
    void queryConsumption_secondReadOfSameRange_doesNotRefetchFromConnector() {
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-01T00:30:00Z");
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(accountService.getConsumption(eq(MPAN), eq(METER_SERIAL), any(), any()))
                .thenReturn(completedFuture(List.of(consumption("2024-01-01T00:00:00Z", "2024-01-01T00:30:00Z", 0.3),
                                                    consumption("2024-01-01T00:30:00Z", "2024-01-01T01:00:00Z", 0.4))));
        service.start();

        readTwice(() -> service.queryConsumption("user-1", MPAN, METER_SERIAL, from, to));

        verify(accountService, times(1)).getConsumption(any(), any(), any(), any());
    }

    @Test
    void queryConsumption_afterAnEarlierProviderOnTheSameCacheStopped_fetchesThroughThisProvidersAccount(@Mock OctopusAccountService earlierAccountService) {
        Instant earlierDay = Instant.parse("2023-12-31T00:00:00Z");
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-01T00:30:00Z");
        when(octopusEnergy.account(ACCOUNT_ID, API_KEY)).thenReturn(earlierAccountService, accountService);
        when(earlierAccountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(earlierAccountService.getConsumption(eq(MPAN), eq(METER_SERIAL), any(), any())).thenReturn(completedFuture(List.of()));
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(accountService.getConsumption(eq(MPAN), eq(METER_SERIAL), any(), any()))
                .thenReturn(completedFuture(List.of(consumption("2024-01-01T00:00:00Z", "2024-01-01T00:30:00Z", 0.3))));
        // The earlier provider defines the user's consumption stream, then stops, as the provider of a restarted user app does.
        OctopusEnergyProviderService earlierService = createService(clock.createSingleThreadedSchedulingExecutor("earlier-provider"));
        earlierService.start();
        CompletableFuture<ImmutableMap<Instant, ConsumptionRow>> earlierRead = earlierService.queryConsumption("user-1",
                                                                                                               MPAN,
                                                                                                               METER_SERIAL,
                                                                                                               earlierDay,
                                                                                                               earlierDay);
        clock.tick();
        assertThat(earlierRead).succeedsWithin(Duration.ZERO);
        earlierService.stop();
        service.start();

        CompletableFuture<ImmutableMap<Instant, ConsumptionRow>> result = service.queryConsumption("user-1", MPAN, METER_SERIAL, from, to);
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).satisfies(rows -> assertThat(rows).containsOnlyKeys(from));
        verify(earlierAccountService, times(1)).getConsumption(any(), any(), any(), any());
    }

    @Test
    void latestConsumptionInstant_returnsLatestPublishedSlot_viaDirectConnectorCall() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        when(accountService.getConsumption(eq(MPAN), eq(METER_SERIAL), any(), any()))
                .thenReturn(completedFuture(List.of(
                        consumption("2026-06-01T00:00:00Z", "2026-06-01T00:30:00Z", 0.3),
                        consumption("2026-06-02T11:30:00Z", "2026-06-02T12:00:00Z", 0.5))));
        service.start();

        CompletableFuture<Optional<Instant>> result = service.latestConsumptionInstant(MPAN, METER_SERIAL);
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).satisfies(latest -> assertThat(latest).hasValue(Instant.parse("2026-06-02T11:30:00Z")));
        // Direct connector call — the frontier probe must NOT route through the (tombstoning) consumption cache stream.
        verify(accountService, times(1)).getConsumption(any(), any(), any(), any());
    }

    @Test
    void queryProducts_returnsOctopusListingOfTheProductsAvailableThen() {
        CompletableFuture<List<Product>> listing = completedFuture(List.of());
        when(octopusEnergy.listProducts(START)).thenReturn(listing);
        service.start();

        assertThat(service.queryProducts(START)).isSameAs(listing);
    }

    @Test
    void queryProductDetails_returnsOctopusDetailsOfTheProduct() {
        CompletableFuture<ProductDetails> details = new CompletableFuture<>();
        when(octopusEnergy.getProductDetails(AGILE_PRODUCT)).thenReturn(details);
        service.start();

        assertThat(service.queryProductDetails(AGILE_PRODUCT)).isSameAs(details);
    }

    @ParameterizedTest(name = "{2}")
    @MethodSource
    void construction_refusesANonPositiveDuration(Duration forwardWindow, Duration accountPollInterval, String expectedMessage) {
        SchedulingExecutor serviceExecutor = clock.createSingleThreadedSchedulingExecutor("refused-provider");

        assertThatThrownBy(() -> createService(serviceExecutor, RetryableOperationExecutor.noRetries(), forwardWindow, accountPollInterval))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(expectedMessage);
    }

    static Stream<Arguments> construction_refusesANonPositiveDuration() {
        return Stream.of(arguments(Duration.ZERO, ACCOUNT_POLL_INTERVAL, "forwardWindow must be positive: PT0S"),
                         arguments(FORWARD_WINDOW, Duration.ZERO, "accountPollInterval must be positive: PT0S"),
                         arguments(FORWARD_WINDOW, Duration.ofHours(-1), "accountPollInterval must be positive: PT-1H"));
    }

    /// Moves the clock just past the `pollNumber`-th account poll after the first one, and runs what is due.
    private void advanceToPoll(int pollNumber) {
        clock.setTimeAndTick(START.plus(secondPollDelay(ACCOUNT_POLL_INTERVAL)).plus(ACCOUNT_POLL_INTERVAL.multipliedBy(pollNumber - 1)).plusSeconds(1));
    }

    private OctopusEnergyProviderService createService(SchedulingExecutor serviceExecutor) {
        return createService(serviceExecutor, RetryableOperationExecutor.noRetries());
    }

    private OctopusEnergyProviderService createService(SchedulingExecutor serviceExecutor, RetryableOperationExecutor retryExecutor) {
        return createService(serviceExecutor, retryExecutor, FORWARD_WINDOW, ACCOUNT_POLL_INTERVAL);
    }

    private OctopusEnergyProviderService createService(SchedulingExecutor serviceExecutor,
                                                       RetryableOperationExecutor retryExecutor,
                                                       Duration forwardWindow,
                                                       Duration accountPollInterval) {
        return new OctopusEnergyProviderService(
                () -> serviceExecutor,
                clock,
                () -> RNG_VALUE,
                octopusEnergy,
                () -> octopusEnergy.account(ACCOUNT_ID, API_KEY),
                forwardWindow,
                accountPollInterval,
                cache,
                taskFailureRegistry,
                (runner, service, fetchHistory, state) -> new AccountNodeImpl(retryExecutor,
                                                                              accountPollInterval,
                                                                              () -> RNG_VALUE,
                                                                              runner,
                                                                              service,
                                                                              fetchHistory,
                                                                              state),
                (runner, accountNode) -> new AgreementWindowNodeImpl(forwardWindow, runner, accountNode),
                (runner, agreementWindowNode, resolutionHistory) -> new TariffSourcesNodeImpl(tariffRegistry, runner, agreementWindowNode, resolutionHistory),
                (runner, agreementWindowNode, tariffSourcesNode, latestForecasts) -> new ForecastNodeImpl(priceForecastRegistry,
                                                                                                          runner,
                                                                                                          agreementWindowNode,
                                                                                                          tariffSourcesNode,
                                                                                                          latestForecasts),
                (runner, accountNode, agreementWindowNode, tariffPricesNode, forecastNode, tariffTimelineNode) -> new JoinedPricesNodeImpl(forwardWindow,
                                                                                                                                           runner,
                                                                                                                                           accountNode,
                                                                                                                                           agreementWindowNode,
                                                                                                                                           tariffPricesNode,
                                                                                                                                           forecastNode,
                                                                                                                                           tariffTimelineNode));
    }

    /// Runs a cache-backed query twice over the same range, draining the provider's executor after each so the futures complete deterministically.
    private void readTwice(Supplier<CompletableFuture<?>> query) {
        CompletableFuture<?> first = query.get();
        clock.tick();
        assertThat(first).succeedsWithin(Duration.ZERO);
        CompletableFuture<?> second = query.get();
        clock.tick();
        assertThat(second).succeedsWithin(Duration.ZERO);
    }

    private static CompletableFuture<TariffPriceSource> createPricedSource(OctopusTariffPriceService service,
                                                                           TariffPricing pricing,
                                                                           boolean supplierManagedCharging,
                                                                           String productName) {
        return completedFuture(new TariffPriceSource.Priced(service, pricing, supplierManagedCharging, productName));
    }

    /// @param to the period's exclusive end, `null` for an open-ended period
    private static TariffPeriod createPeriod(Instant from,
                                             @Nullable Instant to,
                                             String productName,
                                             TariffPricing pricing,
                                             boolean supplierManagedCharging) {
        return TariffPeriod.builder()
                           .setFrom(from)
                           .setTo(to)
                           .setProductName(productName)
                           .setPricing(pricing)
                           .setSupplierManagedCharging(supplierManagedCharging)
                           .build();
    }

    private static StandardUnitRate rate(String validFrom, String validTo, double valueIncVat) {
        return StandardUnitRate.builder()
                               .setValidFrom(Instant.parse(validFrom))
                               .setValidTo(Instant.parse(validTo))
                               .setValueExcVat(valueIncVat / 1.05)
                               .setValueIncVat(valueIncVat)
                               .build();
    }

    private static StandingCharge standingCharge(String validFrom, String validTo, double valueIncVat) {
        return StandingCharge.builder()
                             .setValidFrom(Instant.parse(validFrom))
                             .setValidTo(Instant.parse(validTo))
                             .setValueExcVat(valueIncVat / 1.05)
                             .setValueIncVat(valueIncVat)
                             .build();
    }

    private static ConsumptionRow consumption(String intervalStart, String intervalEnd, double kwh) {
        return ConsumptionRow.builder()
                             .setIntervalStart(Instant.parse(intervalStart))
                             .setIntervalEnd(Instant.parse(intervalEnd))
                             .setConsumption(kwh)
                             .build();
    }

    private static OctopusAccountData account(String tariffCode) {
        return createAccountWithAgreements(createTariffOverTheTestWindow(tariffCode));
    }

    private static OctopusAccountData accountWithExportThenImport(String exportTariffCode, String importTariffCode) {
        return OctopusAccountData.builder()
                                 .addProperties(AccountProperty.builder()
                                                               .addElectricityMeterPoints(meterPoint(true, createTariffOverTheTestWindow(exportTariffCode)))
                                                               .addElectricityMeterPoints(meterPoint(false, createTariffOverTheTestWindow(importTariffCode)))
                                                               .build())
                                 .build();
    }

    private static OctopusAccountData createAccountWithAgreements(Tariff... agreements) {
        return createAccountWithMeterPoints(meterPoint(false, agreements));
    }

    private static OctopusAccountData createAccountWithMeterPoints(ElectricityMeterPoint... meterPoints) {
        return OctopusAccountData.builder()
                                 .addProperties(AccountProperty.builder().addElectricityMeterPoints(meterPoints).build())
                                 .build();
    }

    /// @param validTo the agreement's exclusive end, `null` for an open-ended agreement with no end date
    private static Tariff createTariff(String tariffCode, String validFrom, @Nullable String validTo) {
        return createTariff(tariffCode, Instant.parse(validFrom), mapIfNotNull(validTo, Instant::parse));
    }

    private static ElectricityMeterPoint meterPoint(boolean isExport, Tariff... agreements) {
        return ElectricityMeterPoint.builder()
                                    .setMpan(MPAN)
                                    .addMeters(ElectricityMeter.builder().setSerialNumber(METER_SERIAL).build())
                                    .addTariffs(agreements)
                                    .setExport(isExport)
                                    .build();
    }

    /// Returns the [AccountFetchResult.Loaded] that a fetch of [#account(String)] publishes.
    private static AccountFetchResult createLoadedResult(String tariffCode) {
        return new AccountFetchResult.Loaded(createAccountDetails(tariffCode));
    }

    /// Returns the account details that [#account(String)] yields.
    private static OctopusAccountDetails createAccountDetails(String tariffCode) {
        return new OctopusAccountDetails(List.of(MeterPoint.builder()
                                                           .setMpan(MPAN)
                                                           .addMeterSerials(METER_SERIAL)
                                                           .addTariffs(createTariffOverTheTestWindow(tariffCode))
                                                           .setExport(false)
                                                           .build()));
    }

    private static Tariff createTariffOverTheTestWindow(String tariffCode) {
        return createTariff(tariffCode, TARIFF_VALID_FROM, TARIFF_VALID_TO);
    }

    /// @param validTo the agreement's exclusive end, `null` for an open-ended agreement with no end date
    private static Tariff createTariff(String tariffCode, Instant validFrom, @Nullable Instant validTo) {
        return Tariff.builder()
                     .setTariffCode(tariffCode)
                     .setValidFrom(validFrom)
                     .setValidTo(validTo)
                     .build();
    }

    private static Prices prices(String start, int idxOfPredictedPriceStart, Double... pricesPerSlot) {
        return new Prices(Instant.parse("2024-01-01T" + start + ":00Z"),
                          new PriceProfile(OctopusPriceSlots.SLOT_LENGTH_SEC, idxOfPredictedPriceStart, List.of(pricesPerSlot)));
    }

    /// Starts a service whose account poll retries once, subscribes to its account details and prices, and runs its first poll.
    private Deliveries startRetryingService() {
        OctopusEnergyProviderService retryingService = createService(clock.createSingleThreadedSchedulingExecutor("retrying-provider"),
                                                                     new RetryingOnceExecutor());
        var deliveries = new Deliveries(new ArrayList<>(), new ArrayList<>());
        retryingService.start();
        retryingService.subscribeToAccountDetails(deliveries.accountResults()::add);
        retryingService.subscribeToPrices(deliveries.priceResults()::add);
        clock.tick();
        return deliveries;
    }

    /// Starts a service that polls every [#SHORT_POLL_INTERVAL] through a [ThrowingAtTheSecondCallExecutor] and fetches an account on [#AGILE_TARIFF_A].
    /// Then subscribes to the account details and prices of the service, and publishes the prices of that tariff and the forecast for its region.
    private Deliveries startShortPollingServiceWithAgileAPricesAndAForecast() {
        when(accountService.getAccount()).thenReturn(completedFuture(account(AGILE_TARIFF_A)));
        OctopusEnergyProviderService shortPollingService = createService(clock.createSingleThreadedSchedulingExecutor("short-polling-provider"),
                                                                         new ThrowingAtTheSecondCallExecutor(),
                                                                         FORWARD_WINDOW,
                                                                         SHORT_POLL_INTERVAL);
        var deliveries = new Deliveries(new ArrayList<>(), new ArrayList<>());
        shortPollingService.start();
        shortPollingService.subscribeToAccountDetails(deliveries.accountResults()::add);
        shortPollingService.subscribeToPrices(deliveries.priceResults()::add);
        clock.tick();
        agileRegionA.publish(prices("10:00", 1, 5.0));
        clock.tick();
        forecastRegionA.publish(prices("10:00", 0, 7.0, 9.0));
        clock.tick();
        return deliveries;
    }

    /// Runs the second poll of a service started by [#startShortPollingServiceWithAgileAPricesAndAForecast()]. That poll panics the graph of the service,
    /// and this method waits for the graph to be rebuilt.
    private void panicAtTheSecondPollAndRebuild() {
        clock.setTimeAndTick(START.plus(secondPollDelay(SHORT_POLL_INTERVAL)));
        clock.advanceTimeAndTick(REBUILD_WAIT);
    }

    /// @return when a service started by [#startShortPollingServiceWithAgileAPricesAndAForecast()] polls the account for the third time
    private static Instant thirdShortPoll() {
        return START.plus(secondPollDelay(SHORT_POLL_INTERVAL)).plus(SHORT_POLL_INTERVAL);
    }

    /// @return how long after the first poll, which starts at [#START], the service polls the account a second time
    private static Duration secondPollDelay(Duration pollInterval) {
        return Duration.ofNanos((long) (pollInterval.toNanos() * RNG_VALUE));
    }

    /// @return the descriptions of the tasks whose failures are reported from now on
    private List<String> captureReportedTasks() {
        List<String> reportedTasks = new ArrayList<>();
        taskFailureRegistry.addExceptionHandler((taskDescription, _) -> reportedTasks.add(taskDescription));
        return reportedTasks;
    }

    private record Deliveries(List<AccountFetchResult> accountResults, List<PriceResult> priceResults) {
    }

    /// Subscribes to one of the streams of an [OctopusEnergyProviderService], adding each delivery to `deliveries`, and returns the subscription.
    private interface StreamSubscriber {
        Closeable subscribe(OctopusEnergyProviderService service, List<Object> deliveries);
    }

    /// A [RetryableOperationExecutor] that retries a failed attempt once, passing the failure to `backoffEventConsumer` first, as a real executor does between
    /// attempts.
    private static final class RetryingOnceExecutor implements RetryableOperationExecutor {
        @Override
        public <T> CompletableFuture<T> withBackOffAndRetry(String operationName,
                                                            Supplier<? extends CompletableFuture<T>> action,
                                                            BiConsumer<Long, Throwable> backoffEventConsumer) {
            return action.get().handle((result, throwable) -> {
                if (throwable == null) {
                    return completedFuture(result);
                }
                backoffEventConsumer.accept(0L, throwable);
                return action.get();
            }).thenCompose(future -> future);
        }
    }

    /// A [RetryableOperationExecutor] that runs each action once, and throws instead at its second call, as a bug in the poll would.
    private static final class ThrowingAtTheSecondCallExecutor implements RetryableOperationExecutor {
        private int callCount;

        @Override
        public <T> CompletableFuture<T> withBackOffAndRetry(String operationName,
                                                            Supplier<? extends CompletableFuture<T>> action,
                                                            BiConsumer<Long, Throwable> backoffEventConsumer) {
            if (++callCount == 2) {
                throw new IllegalStateException("poll bug");
            }
            return action.get();
        }
    }

    /// Hand-rolled fake of [OctopusTariffPriceService] that lets tests observe the subscriber list and publish results synchronously. A new subscriber
    /// receives the latest result, as from the real services.
    private static final class FakeTariffPriceService implements OctopusTariffPriceService {
        private final List<Consumer<PriceResult>> subscribers = new ArrayList<>();
        private final List<Consumer<Instant>> refreshTimeSubscribers = new ArrayList<>();
        private @Nullable PriceResult latestResult;

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public Closeable subscribeToPrices(Consumer<PriceResult> consumer) {
            subscribers.add(consumer);
            if (latestResult != null) {
                consumer.accept(latestResult);
            }
            return () -> subscribers.remove(consumer);
        }

        @Override
        public Closeable subscribeToNextRefreshTime(Consumer<Instant> consumer) {
            refreshTimeSubscribers.add(consumer);
            return () -> refreshTimeSubscribers.remove(consumer);
        }

        void publish(PriceResult result) {
            latestResult = result;
            for (var s : new ArrayList<>(subscribers)) {
                s.accept(result);
            }
        }

        void publishRefreshTime(Instant value) {
            for (var s : new ArrayList<>(refreshTimeSubscribers)) {
                s.accept(value);
            }
        }
    }
}
