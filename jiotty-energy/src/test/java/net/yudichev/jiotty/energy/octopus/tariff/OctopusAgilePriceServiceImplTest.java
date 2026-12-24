package net.yudichev.jiotty.energy.octopus.tariff;

import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.metrics.NoopMeterRegistry;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.StandardUnitRate;
import net.yudichev.jiotty.energy.EnergyPriceService;
import net.yudichev.jiotty.energy.PriceResult;
import net.yudichev.jiotty.energy.Prices;
import net.yudichev.jiotty.energy.octopus.OctopusPriceSlots;
import net.yudichev.jiotty.timeseriescache.InMemoryTimeSeriesCache;
import org.apache.logging.log4j.Level;
import org.assertj.core.api.ObjectAssert;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static java.time.temporal.ChronoUnit.MINUTES;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.lang.CompletableFutures.failure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("OctalInteger")
@ExtendWith(MockitoExtension.class)
class OctopusAgilePriceServiceImplTest {

    private static final String PRODUCT_CODE = "AGILE-23-12-06";
    private static final String TARIFF_CODE = "E-1R-AGILE-23-12-06-A";

    private ProgrammableClock clock;
    @Mock
    private OctopusRegionService regionService;
    private OctopusAgilePriceServiceImpl service;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock().withMdc().withGlobalMdc(true);
        clock.setTime(time(1, 14, 0));
        var executor = clock.createSingleThreadedSchedulingExecutor("thread");
        var cache = new InMemoryTimeSeriesCache();
        service = new OctopusAgilePriceServiceImpl(() -> executor,
                                                   clock,
                                                   () -> 0.5,
                                                   new NoopMeterRegistry(),
                                                   cache,
                                                   new ListenerBackedTaskExceptionHandlerRegistry(),
                                                   regionService,
                                                   PRODUCT_CODE,
                                                   TARIFF_CODE);

        lenient().when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                 .thenReturn(completedFuture(prices(time(1, 14, 0), time(1, 23, 00))));
    }

    @Test
    void scenario() {
        service.start();
        clock.tick();
        assertPricesAvailable(time(1, 14, 00), time(1, 23, 00));

        for (int day = 1; day < 4; day += 2) {
            reset(regionService);

            // normal case - after 16:00 on day 1 prices are available until 23:00 next day
            when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                    .thenReturn(completedFuture(prices(time(day, 16, 00), time(day + 1, 23, 00))));
            clock.setTimeAndTick(time(day, 16, 00).plusNanos(12));
            assertPricesAvailable(time(day, 16, 00), time(day + 1, 23, 00));
            reset(regionService);

            // next day, for some reason, prices are not yet available for the day after, even after 16:00
            when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                    .thenReturn(completedFuture(prices(time(day + 1, 16, 00), time(day + 1, 23, 00))));
            clock.setTimeAndTick(time(day + 1, 16, 00));
            assertPricesAvailable(time(day + 1, 16, 00), time(day + 1, 23, 00));

            // 1st poll - still not there
            clock.setTimeAndTick(time(day + 1, 16, 05));
            assertPricesAvailable(time(day + 1, 16, 00), time(day + 1, 23, 00));

            // 2nd poll - now we're talking
            reset(regionService);
            when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                    .thenReturn(completedFuture(prices(time(day + 1, 16, 00), time(day + 2, 23, 00))));
            clock.setTimeAndTick(time(day + 1, 16, 10));
            assertPricesAvailable(time(day + 1, 16, 00), time(day + 2, 23, 00));

            // ensure polling stopped — advance time, expect no further price changes
            clock.setTimeAndTick(time(day + 1, 16, 50));
            assertPricesAvailable(time(day + 1, 16, 00), time(day + 2, 23, 00));
        }
    }

    /// The publication window opens at 16:00 *London*, so under BST the daily retrieval falls due at 15:00Z.
    @Test
    void publicationWindowAnchorsToLondonTimeUnderBst() {
        clock.setTime(bstTime(1, 14, 00));
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(bstTime(1, 14, 00), bstTime(1, 23, 00))));
        service.start();
        clock.tick();
        assertPricesAvailable(bstTime(1, 14, 00), bstTime(1, 23, 00));

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(bstTime(1, 16, 00), bstTime(2, 23, 00))));

        clock.setTimeAndTick(Instant.parse("2024-07-01T14:59:59Z"));
        assertPricesAvailable(bstTime(1, 14, 00), bstTime(1, 23, 00));

        clock.setTimeAndTick(Instant.parse("2024-07-01T15:00:00Z"));
        assertPricesAvailable(bstTime(1, 16, 00), bstTime(2, 23, 00));
    }

    /// After the day boundary passes with the next Agile day's prices unpublished, the poll continues at the longer interval and retrieves the prices once
    /// Octopus publish them.
    @Test
    void pollContinuesPastTheDayBoundaryUntilPricesArrive() {
        service.start();
        clock.tick();

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertPricesAvailable(time(1, 16, 00), time(1, 23, 00));

        // still nothing an hour and a half after the boundary, and the app is still asking
        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(2, 00, 30));
        verify(regionService, atLeast(1)).getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any());

        // they finally land overnight
        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(2, 23, 00))));
        clock.setTimeAndTick(time(2, 01, 00));
        assertPricesAvailable(time(1, 16, 00), time(2, 23, 00));

        // and the polling stops once they have
        reset(regionService);
        lenient().when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                 .thenReturn(completedFuture(prices(time(1, 16, 00), time(2, 23, 00))));
        clock.setTimeAndTick(time(2, 04, 00));
        verify(regionService, never()).getStandardUnitRates(any(), any(), any(), any());
    }

    /// A poll left over from a day whose prices never arrived must not stop the next window's retrieval from happening.
    @Test
    void publicationWindowRetrievesWhileAnEarlierPollIsStillPending() {
        service.start();
        clock.tick();

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertPricesAvailable(time(1, 16, 00), time(1, 23, 00));

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(2, 16, 00), time(3, 23, 00))));
        clock.setTimeAndTick(time(2, 16, 00));
        assertPricesAvailable(time(2, 16, 00), time(3, 23, 00));
    }

    /// Stopping the service abandons a poll it had armed, so a stopped tariff makes no further calls on Octopus.
    @Test
    void stopCancelsAnArmedPoll() {
        service.start();
        clock.tick();

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertPricesAvailable(time(1, 16, 00), time(1, 23, 00));

        service.stop();
        clock.tick();

        reset(regionService);
        lenient().when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                 .thenReturn(completedFuture(prices(time(1, 16, 00), time(2, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 05));
        verify(regionService, never()).getStandardUnitRates(any(), any(), any(), any());
    }

    /// A fetch that is still in flight when the service stops, and then completes with prices that end before the expected publication does, arms no poll.
    @Test
    void fetchCompletingAfterStop_armsNoPoll() {
        service.start();
        clock.tick();

        reset(regionService);
        var inFlightFetch = new CompletableFuture<List<StandardUnitRate>>();
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any())).thenReturn(inFlightFetch);
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        verify(regionService).getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any());

        service.stop();
        clock.tick();
        inFlightFetch.complete(prices(time(1, 16, 00), time(1, 23, 00)));
        clock.tick();

        reset(regionService);
        lenient().when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                 .thenReturn(completedFuture(prices(time(1, 16, 00), time(2, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12).plus(OctopusAgilePriceServiceImpl.PUBLICATION_POLL_INTERVAL));
        verify(regionService, never()).getStandardUnitRates(any(), any(), any(), any());
    }

    /// Polling over a profile Octopus has not extended yet must not wake every subscriber every five minutes.
    @Test
    void unchangedPricesAreNotRepublished() {
        service.start();
        clock.tick();

        var notifications = new ArrayList<PriceResult>();
        Closeable subscription = service.subscribeToPrices(notifications::add);
        clock.tick();
        assertThat(notifications).describedAs("image on subscribe").hasSize(1);

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertThat(notifications).describedAs("after the window opened").hasSize(2);

        clock.setTimeAndTick(time(1, 16, 05));
        clock.setTimeAndTick(time(1, 16, 10));
        clock.setTimeAndTick(time(1, 16, 15));
        assertThat(notifications).describedAs("after three polls returning the same prices").hasSize(2);

        subscription.close();
    }

    /// A poll fetches prices from the same instant as the retrieval before it, so polls in later half-hour slots leave the profile's start unchanged and
    /// notify no subscriber.
    @Test
    void pollsInLaterSlots_keepTheProfileStart() {
        service.start();
        clock.tick();
        var notifications = new ArrayList<PriceResult>();
        service.subscribeToPrices(notifications::add);

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        clock.setTimeAndTick(time(1, 16, 45));

        verify(regionService, atLeast(2)).getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any());
        assertThat(notifications).describedAs("the image on subscribe, then the window's prices").hasSize(2);
        assertPricesAvailable(time(1, 16, 00), time(1, 23, 00));
    }

    /// A retry fetches prices from the same instant as the retrieval that failed, so prices that arrive at a retry in a later half-hour slot start at that
    /// instant.
    @Test
    void retryInALaterSlot_fetchesFromTheFailedRetrievalsStart() {
        service.start();
        clock.tick();

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any())).thenReturn(failure("oops"));
        clock.setTimeAndTick(time(1, 16, 00));
        clock.advanceTimeAndTick(OctopusPriceSlots.FAILURE_RETRY_DELAY.multipliedBy(2));

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(2, 23, 00))));
        clock.advanceTimeAndTick(OctopusPriceSlots.FAILURE_RETRY_DELAY);

        assertPricesAvailable(time(1, 16, 00), time(2, 23, 00));
    }

    /// The refresh expectation lets a consumer tell a shortfall that is about to be made up from a shortfall that will stand. The expectation therefore tracks
    /// the three states of the service:
    /// - everything is published;
    /// - a publication is due;
    /// - the prices have a hole that no publication reaches.
    @Test
    void nextRefreshTimeReportsWhetherTheProfileIsAboutToGrow() {
        var received = new ArrayList<Instant>();
        service.start();
        service.subscribeToNextRefreshTime(received::add);
        clock.tick();

        // 14:00 with prices to tonight's boundary: everything Octopus owes has arrived, so the profile grows when today's window opens
        assertThat(received).containsExactly(time(1, 16, 00));

        // after the window opens with tomorrow's prices still missing, one is due and would extend the profile
        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 23, 00))));
        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertThat(received).describedAs("a publication is due, so the profile grows at the next poll")
                            .containsExactly(time(1, 16, 00), time(1, 16, 05));
    }

    /// A profile that stops short of the supplier day's end has a hole before the day now being published. Waiting for that publication would not close the
    /// hole, so the profile grows no earlier than the next window.
    @Test
    void nextRefreshTimeIsTheNextWindowWhenNoPublicationReachesTheGap() {
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 14, 00), time(1, 20, 00))));
        var received = new ArrayList<Instant>();
        service.start();
        service.subscribeToNextRefreshTime(received::add);
        clock.tick();

        clock.setTimeAndTick(time(1, 16, 00).plusNanos(12));
        assertThat(received).last().isEqualTo(time(2, 16, 00));
    }

    /// While the fetched prices end before the expected publication does, the service polls again every
    /// [OctopusAgilePriceServiceImpl#PUBLICATION_POLL_INTERVAL]. Each poll computes the same next refresh time, and subscribers receive it once.
    @Test
    void unchangedNextRefreshTime_isDeliveredOnce() {
        clock.setTime(time(1, 16, 30));
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(1, 16, 00), time(1, 22, 00))));
        List<Instant> refreshTimes = new ArrayList<>();
        service.start();
        service.subscribeToNextRefreshTime(refreshTimes::add);
        clock.tick();

        clock.advanceTimeAndTick(OctopusAgilePriceServiceImpl.PUBLICATION_POLL_INTERVAL);

        verify(regionService, atLeast(2)).getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any());
        assertThat(refreshTimes).containsExactly(time(2, 16, 00));
    }

    @Test
    void octopusFailure_isLoggedNoHigherThanInfo() {
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any())).thenReturn(failure("oops"));

        try (LogCapture log = LogCapture.capture(OctopusAgilePriceServiceImpl.class.getPackageName(), Level.DEBUG)) {
            service.start();
            clock.tick();
            clock.advanceTimeAndTick(OctopusPriceSlots.FAILURE_RETRY_DELAY);

            assertThat(log.lines()).isNotEmpty().allSatisfy(line -> assertThat(line.level().isLessSpecificThan(Level.INFO)).isTrue());
        }
    }

    @Test
    void octopusFailure() {
        service.start();
        clock.tick();
        assertPricesAvailable(time(1, 14, 00), time(1, 23, 00));

        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any())).thenReturn(failure("oops"));
        clock.setTimeAndTick(time(1, 16, 00));
        // then no new prices as octopus call failed
        assertPricesAvailable(time(1, 14, 00), time(1, 23, 00));

        // problems continue until day 2's regular call — and the retries-overran point lands a `PriceRetrievalError` on the result stream
        clock.setTimeAndTick(time(2, 16, 00));
        assertThatCurrentResult().isInstanceOfSatisfying(EnergyPriceService.Failure.PriceRetrievalError.class,
                                                         error -> assertThat(error.cause()).hasMessageContaining("oops"));

        // octopus recovered
        reset(regionService);
        when(regionService.getStandardUnitRates(eq(PRODUCT_CODE), eq(TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(prices(time(2, 16, 00), time(3, 23, 00))));
        clock.setTimeAndTick(time(2, 16, 15));
        assertPricesAvailable(time(2, 16, 00), time(3, 23, 00));
    }

    private void assertPricesAvailable(Instant from, Instant to) {
        assertThatCurrentResult().isInstanceOfSatisfying(Prices.class, prices -> {
            assertThat(prices.profileStart()).describedAs("profile start").isEqualTo(from);
            assertThat(prices.profileEnd()).describedAs("profile end").isEqualTo(to);
        });
    }

    /// Returns an assertion on the result that a new subscriber of [BaseOctopusTariffPriceService#subscribeToPrices] receives on subscribing.
    private ObjectAssert<PriceResult> assertThatCurrentResult() {
        List<PriceResult> results = new ArrayList<>();
        Closeable subscription = service.subscribeToPrices(results::add);
        clock.tick();
        subscription.close();
        return assertThat(results).singleElement();
    }

    private static List<StandardUnitRate> prices(Instant from, Instant to) {
        var result = new ArrayList<StandardUnitRate>();
        Instant validTo = to;
        while (validTo.isAfter(from)) {
            result.add(StandardUnitRate.builder().setValidFrom(validTo.minus(30, MINUTES)).setValidTo(validTo).setValueExcVat(13).setValueIncVat(14).build());
            validTo = validTo.minus(30, MINUTES);
        }
        return result;
    }

    private static Instant time(int day, int hour, int min) {
        return LocalDateTime.of(2024, 1, day, hour, min, 00).atZone(OctopusPriceSlots.UK_ZONE).toInstant();
    }

    /// The same wall clock as [#time], in July, when Europe/London is an hour ahead of UTC, so a daily retrieval resolved in UTC falls an hour late.
    private static Instant bstTime(int day, int hour, int min) {
        return LocalDateTime.of(2024, 7, day, hour, min, 00).atZone(OctopusPriceSlots.UK_ZONE).toInstant();
    }
}
