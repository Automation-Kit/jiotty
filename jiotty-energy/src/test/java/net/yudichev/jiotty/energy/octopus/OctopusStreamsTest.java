package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountService;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.StandardUnitRate;
import net.yudichev.jiotty.connector.octopusenergy.StandingCharge;
import net.yudichev.jiotty.timeseriescache.InMemoryTimeSeriesCache;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache;
import net.yudichev.jiotty.timeseriescache.TimeSeriesStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.OptionalDouble;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static net.yudichev.jiotty.energy.octopus.OctopusPriceSlots.SLOT_LENGTH;
import static net.yudichev.jiotty.energy.octopus.OctopusPriceSlots.UK_ZONE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.ECONOMY_7_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createFlexibleProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createVariants;
import static net.yudichev.jiotty.energy.octopus.TestRates.createRate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyChar;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OctopusStreamsTest {

    private static final String PRODUCT = "AGILE-24-10-01";
    private static final String TARIFF = "E-1R-AGILE-24-10-01-A";
    private static final String GO_PRODUCT = "GO-VAR-22-10-14";
    private static final String GO_TARIFF = "E-1R-GO-VAR-22-10-14-A";
    private static final String TRACKER_PRODUCT = "SILVER-25-09-02";
    private static final String TRACKER_TARIFF = "E-1R-SILVER-25-09-02-A";
    private static final double DAY_PRICE = 34.4638;
    private static final double NIGHT_PRICE = 9.9;
    private static final String MPAN = "9999999999999";
    private static final String SERIAL = "99XXX99999";
    private static final String USER = "userId";

    private final ProgrammableClock clock = new ProgrammableClock();
    private TimeSeriesCache cache;
    @Mock
    private OctopusRegionService regionService;
    @Mock
    private OctopusAccountService accountService;
    @Mock
    private OctopusEnergy octopusEnergy;

    @BeforeEach
    void setUp() {
        cache = new InMemoryTimeSeriesCache();
        clock.setTime(Instant.parse("2026-11-21T12:00:00Z"));
    }

    @Test
    void defineUnitPricesStream_directDebitRowWins_inEitherResponseOrder() {
        Instant slot = Instant.parse("2026-10-15T00:00:00Z");
        StandardUnitRate directDebit = rate("2026-09-30T23:00:00Z", "2026-12-31T00:00:00Z", 26.554).withPaymentMethod(OctopusStreams.DIRECT_DEBIT);
        StandardUnitRate nonDirectDebit = rate("2026-09-30T23:00:00Z", "2026-12-31T00:00:00Z", 28.0484).withPaymentMethod("NON_DIRECT_DEBIT");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(directDebit, nonDirectDebit)))
                .thenReturn(completedFuture(List.of(nonDirectDebit, directDebit)));

        assertThat(defineStandardUnitPricesStream(cache).readRange(slot, slot).getNow(null)).containsExactly(entry(slot, createPrice(26.554)));
        assertThat(defineStandardUnitPricesStream(new InMemoryTimeSeriesCache()).readRange(slot, slot).getNow(null))
                .containsExactly(entry(slot, createPrice(26.554)));
    }

    @Test
    void defineStandingChargesStream_directDebitRowWins_inEitherResponseOrder() {
        Instant day = Instant.parse("2026-10-15T00:00:00Z");
        StandingCharge directDebit = createCharge("2026-09-30T23:00:00Z", "2026-12-31T00:00:00Z", 54.44, OctopusStreams.DIRECT_DEBIT);
        StandingCharge nonDirectDebit = createCharge("2026-09-30T23:00:00Z", "2026-12-31T00:00:00Z", 61.74, "NON_DIRECT_DEBIT");
        when(regionService.getStandingCharges(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(directDebit, nonDirectDebit)))
                .thenReturn(completedFuture(List.of(nonDirectDebit, directDebit)));

        assertThat(OctopusStreams.defineStandingChargesStream(cache, regionService, clock, PRODUCT, TARIFF).readRange(day, day).getNow(null))
                .containsExactly(entry(day, directDebit));
        assertThat(OctopusStreams.defineStandingChargesStream(new InMemoryTimeSeriesCache(), regionService, clock, PRODUCT, TARIFF)
                                 .readRange(day, day)
                                 .getNow(null))
                .containsExactly(entry(day, directDebit));
    }

    @Test
    void defineUnitPricesStream_openEndedRate_cachesAPastSlot_andLeavesAFutureSlotToBeRequestedAgain() {
        Instant pastSlot = Instant.parse("2026-11-21T11:30:00Z");
        Instant futureSlot = Instant.parse("2026-11-21T12:30:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-09-30T23:00:00Z", 26.554))));
        TimeSeriesStream<UnitPrice> stream = defineStandardUnitPricesStream(cache);

        assertThat(stream.readRange(pastSlot, futureSlot).getNow(null)).containsOnlyKeys(pastSlot, Instant.parse("2026-11-21T12:00:00Z"));
        assertThat(stream.readRange(pastSlot, pastSlot).getNow(null)).containsOnlyKeys(pastSlot);
        verify(regionService, times(1)).getStandardUnitRates(any(), any(), any(), any());

        assertThat(stream.readRange(futureSlot, futureSlot).getNow(null)).isEmpty();
        verify(regionService, times(2)).getStandardUnitRates(any(), any(), any(), any());
    }

    /// Tomorrow's published Agile prices have an end, so they are final and cached.
    @Test
    void defineUnitPricesStream_futureRateWithAnEnd_isCached() {
        Instant futureSlot = Instant.parse("2026-11-22T10:00:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2026-11-22T10:00:00Z", "2026-11-22T10:30:00Z", 18.2))));
        TimeSeriesStream<UnitPrice> stream = defineStandardUnitPricesStream(cache);

        assertThat(stream.readRange(futureSlot, futureSlot).getNow(null)).containsExactly(entry(futureSlot, createPrice(18.2)));
        assertThat(stream.readRange(futureSlot, futureSlot).getNow(null)).containsExactly(entry(futureSlot, createPrice(18.2)));
        verify(regionService, times(1)).getStandardUnitRates(any(), any(), any(), any());
    }

    @Test
    void defineStandingChargesStream_openEndedCharge_leavesAFutureDayToBeRequestedAgain() {
        Instant futureDay = Instant.parse("2026-11-22T00:00:00Z");
        when(regionService.getStandingCharges(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(StandingCharge.builder()
                                                                  .setValidFrom(Instant.parse("2026-09-30T23:00:00Z"))
                                                                  .setValueExcVat(54.44)
                                                                  .setValueIncVat(54.44)
                                                                  .build())));
        TimeSeriesStream<StandingCharge> stream = OctopusStreams.defineStandingChargesStream(cache, regionService, clock, PRODUCT, TARIFF);

        assertThat(stream.readRange(futureDay, futureDay).getNow(null)).isEmpty();
        assertThat(stream.readRange(futureDay, futureDay).getNow(null)).isEmpty();

        verify(regionService, times(2)).getStandingCharges(any(), any(), any(), any());
    }

    @Test
    void defineUnitPricesStream_halfHourlyRates_mapEachSlotToItsWindow() {
        // readRange is inclusive both ends; from=00:00, to=00:30 requests two half-hour slots: 00:00 + 00:30.
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(
                        rate("2024-01-15T00:00:00Z", "2024-01-15T00:30:00Z", 14.0),
                        rate("2024-01-15T00:30:00Z", "2024-01-15T01:00:00Z", 15.0),
                        // Row whose window covers no requested slot — must not appear in the result.
                        rate("2024-01-15T01:00:00Z", "2024-01-15T01:30:00Z", 16.0))));

        assertThat(defineStandardUnitPricesStream(cache).readRange(from, to).getNow(null))
                .containsExactly(entry(Instant.parse("2024-01-15T00:00:00Z"), createPrice(14.0)),
                                 entry(Instant.parse("2024-01-15T00:30:00Z"), createPrice(15.0)));
    }

    @Test
    void defineUnitPricesStream_flatTariff_mapsEverySlotToTheCoveringWindow() {
        // A non-half-hourly tariff publishes one wide rate window. Every requested half-hour slot must resolve to that covering rate even though the window
        // starts on none of them — the case the covering-window lookup adds over a plain validFrom index.
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");   // three slots: 00:00, 00:30, 01:00
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2024-01-01T00:00:00Z", "2024-02-01T00:00:00Z", 24.5))));

        assertThat(defineStandardUnitPricesStream(cache).readRange(from, to).getNow(null))
                .containsOnlyKeys(Instant.parse("2024-01-15T00:00:00Z"),
                                  Instant.parse("2024-01-15T00:30:00Z"),
                                  Instant.parse("2024-01-15T01:00:00Z"))
                .allSatisfy((_, unitPrice) -> assertThat(unitPrice).isEqualTo(createPrice(24.5)));
    }

    @Test
    void defineUnitPricesStream_openEndedRate_coversEverySlotFromItsStart() {
        // The rate in force on a variable tariff has no end date yet; every requested slot from its start on resolves to it.
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2024-01-01T00:00:00Z", 24.255))));

        assertThat(defineStandardUnitPricesStream(cache).readRange(from, to).getNow(null))
                .containsOnlyKeys(Instant.parse("2024-01-15T00:00:00Z"), Instant.parse("2024-01-15T00:30:00Z"))
                .allSatisfy((_, unitPrice) -> assertThat(unitPrice).isEqualTo(createPrice(24.255)));
    }

    @Test
    void defineUnitPricesStream_secondReadOfSameSlots_servesFromCache_noSecondFetch() {
        Instant slot = Instant.parse("2024-01-15T00:00:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2024-01-15T00:00:00Z", "2024-01-15T00:30:00Z", 14.0))));

        TimeSeriesStream<UnitPrice> stream = defineStandardUnitPricesStream(cache);
        stream.readRange(slot, slot).getNow(null);
        stream.readRange(slot, slot).getNow(null);

        verify(regionService, times(1)).getStandardUnitRates(any(), any(), any(), any());
    }

    @Test
    void defineUnitPricesStream_uncoveredSlot_isNotTombstoned_andIsReFetched() {
        // The stream is shared with the live Agile scheduler, whose future/unpublished slots must stay re-queryable — so an uncovered slot is left absent
        // (not tombstoned). A first read returning no covering rate must therefore re-fetch on the second read.
        Instant slot = Instant.parse("2024-01-15T00:00:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any())).thenReturn(completedFuture(List.of()));   // no rate published yet

        TimeSeriesStream<UnitPrice> stream = defineStandardUnitPricesStream(cache);
        assertThat(stream.readRange(slot, slot).getNow(null)).isEmpty();
        assertThat(stream.readRange(slot, slot).getNow(null)).isEmpty();

        verify(regionService, times(2)).getStandardUnitRates(any(), any(), any(), any());
    }

    @Test
    void defineUnitPricesStream_failedRateFetch_failsTheRead() {
        Instant slot = Instant.parse("2024-01-15T00:00:00Z");
        when(regionService.getStandardUnitRates(eq(PRODUCT), eq(TARIFF), any(), any())).thenReturn(failedFuture(new RuntimeException("Octopus is down")));

        assertThat(defineStandardUnitPricesStream(cache).readRange(slot, slot)).isCompletedExceptionally();
    }

    @Test
    void defineClassifiedUnitPricesStream_singleRateFlexible_takesTheFlatDirectDebitRow() {
        Instant slot = Instant.parse("2026-11-20T10:00:00Z");
        when(octopusEnergy.getProductDetails(FLEXIBLE_PRODUCT_CODE)).thenReturn(completedFuture(createFlexibleProductDetails()));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getStandardUnitRates(eq(FLEXIBLE_PRODUCT_CODE), eq(FLEXIBLE_TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-09-30T23:00:00Z", 28.0484, "NON_DIRECT_DEBIT"),
                                                    createRate("2026-09-30T23:00:00Z", 26.554, OctopusStreams.DIRECT_DEBIT))));

        assertThat(defineClassifiedStream(FLEXIBLE_PRODUCT_CODE, FLEXIBLE_TARIFF_CODE).readRange(slot, slot).getNow(null))
                .containsExactly(entry(slot, createPrice(26.554)));
    }

    @Test
    void defineClassifiedUnitPricesStream_octopusGoBands_mapEachSlotToItsBand() {
        Instant offPeakSlot = Instant.parse("2026-11-20T01:00:00Z");
        Instant peakSlot = Instant.parse("2026-11-20T05:30:00Z");
        when(octopusEnergy.getProductDetails(GO_PRODUCT))
                .thenReturn(completedFuture(createProductDetails(GO_PRODUCT,
                                                                 "Octopus Go",
                                                                 false,
                                                                 createVariants(GO_TARIFF),
                                                                 ImmutableMap.of())));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getStandardUnitRates(eq(GO_PRODUCT), eq(GO_TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2026-11-20T00:30:00Z", "2026-11-20T05:30:00Z", 8.5),
                                                    rate("2026-11-20T05:30:00Z", "2026-11-21T00:30:00Z", 30.1))));

        assertThat(defineClassifiedStream(GO_PRODUCT, GO_TARIFF).readRange(offPeakSlot, peakSlot).getNow(null))
                .contains(entry(offPeakSlot, createPrice(8.5)),
                          entry(Instant.parse("2026-11-20T05:00:00Z"), createPrice(8.5)),
                          entry(peakSlot, createPrice(30.1)));
    }

    /// A Tracker's past day takes the standard unit rate that Octopus published for that day.
    @Test
    void defineClassifiedUnitPricesStream_trackerTariff_takesTheDayStandardUnitRate() {
        Instant slot = Instant.parse("2026-11-20T10:00:00Z");
        when(octopusEnergy.getProductDetails(TRACKER_PRODUCT))
                .thenReturn(completedFuture(createProductDetails(TRACKER_PRODUCT,
                                                                 "Octopus Tracker",
                                                                 true,
                                                                 createVariants(TRACKER_TARIFF),
                                                                 ImmutableMap.of())));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getStandardUnitRates(eq(TRACKER_PRODUCT), eq(TRACKER_TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(rate("2026-11-20T00:00:00Z", "2026-11-21T00:00:00Z", 21.37))));

        assertThat(defineClassifiedStream(TRACKER_PRODUCT, TRACKER_TARIFF).readRange(slot, slot).getNow(null))
                .containsExactly(entry(slot, createPrice(21.37)));
    }

    @Test
    void defineClassifiedUnitPricesStream_failedProductDetailsFetch_failsTheRead_withNoRateRequest() {
        Instant slot = Instant.parse("2026-11-20T10:00:00Z");
        when(octopusEnergy.getProductDetails(FLEXIBLE_PRODUCT_CODE)).thenReturn(failedFuture(new RuntimeException("Octopus is down")));

        assertThat(defineClassifiedStream(FLEXIBLE_PRODUCT_CODE, FLEXIBLE_TARIFF_CODE).readRange(slot, slot)).isCompletedExceptionally();
        verify(octopusEnergy, never()).region(anyChar());
    }

    /// The night price runs from 23:30 to 05:30 by the UK clock, in winter and in summer.
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-19", "2026-07-01"})
    void defineClassifiedUnitPricesStream_fourRateTariff_laysTheNightPriceOnTheUkOffPeakWindow(String date) {
        stubIntelligentGoProduct();
        LocalDate day = LocalDate.parse(date);

        assertBands(defineClassifiedStream(IOG_PRODUCT_CODE, IOG_TARIFF_CODE), day, UK_ZONE, LocalTime.of(23, 0), LocalTime.of(5, 30));
    }

    /// The night price runs from 00:30 to 07:30 UTC, in winter and in summer.
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-18", "2026-06-30"})
    void defineClassifiedUnitPricesStream_economy7Tariff_laysTheNightPriceFrom0030To0730Utc(String date) {
        stubEconomy7Product();
        LocalDate day = LocalDate.parse(date);

        assertBands(defineClassifiedStream(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE), day, ZoneOffset.UTC, LocalTime.of(0, 0), LocalTime.of(7, 30));
    }

    /// The day and night rows are open-ended, so every banded piece is too, and the slots after now are left to be read again.
    @Test
    void defineClassifiedUnitPricesStream_fourRateTariffReadIntoTheFuture_leavesTheSlotsAfterNowAbsent() {
        stubIntelligentGoProduct();
        Instant lastPastSlot = Instant.parse("2026-11-21T12:00:00Z");

        assertThat(defineClassifiedStream(IOG_PRODUCT_CODE, IOG_TARIFF_CODE)
                           .readRange(Instant.parse("2026-11-21T11:30:00Z"), Instant.parse("2026-11-22T02:00:00Z"))
                           .getNow(null))
                .containsOnlyKeys(Instant.parse("2026-11-21T11:30:00Z"), lastPastSlot);
    }

    @Test
    void defineClassifiedUnitPricesStream_economy7TariffReadIntoTheFuture_leavesTheSlotsAfterNowAbsent() {
        stubEconomy7Product();
        clock.setTime(Instant.parse("2026-11-22T03:00:00Z"));

        TimeSeriesStream<UnitPrice> stream = defineClassifiedStream(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE);

        assertThat(stream.readRange(Instant.parse("2026-11-22T02:30:00Z"), Instant.parse("2026-11-22T09:00:00Z")).getNow(null))
                .containsExactly(entry(Instant.parse("2026-11-22T02:30:00Z"), createPrice(NIGHT_PRICE)),
                                 entry(Instant.parse("2026-11-22T03:00:00Z"), createPrice(NIGHT_PRICE)));
    }

    /// The day row was withdrawn before the range, so only the night pieces have a price, and the day slots before and after the night pieces stay
    /// uncovered.
    @Test
    void defineClassifiedUnitPricesStream_withdrawnDayRow_leavesTheDaySlotsUncovered() {
        when(octopusEnergy.getProductDetails(IOG_PRODUCT_CODE))
                .thenReturn(completedFuture(createProductDetails(IOG_PRODUCT_CODE,
                                                                 "Intelligent Octopus Go",
                                                                 false,
                                                                 ImmutableMap.of(),
                                                                 createVariants(IOG_TARIFF_CODE))));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getDayUnitRates(eq(IOG_PRODUCT_CODE), eq(IOG_TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-11-05T00:00:00Z", "2026-11-10T00:00:00Z", DAY_PRICE))));
        when(regionService.getNightUnitRates(eq(IOG_PRODUCT_CODE), eq(IOG_TARIFF_CODE), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-11-05T00:00:00Z", NIGHT_PRICE))));

        assertThat(defineClassifiedStream(IOG_PRODUCT_CODE, IOG_TARIFF_CODE)
                           .readRange(Instant.parse("2026-11-19T23:00:00Z"), Instant.parse("2026-11-20T06:00:00Z"))
                           .getNow(null))
                .doesNotContainKeys(Instant.parse("2026-11-19T23:00:00Z"), Instant.parse("2026-11-20T05:30:00Z"), Instant.parse("2026-11-20T06:00:00Z"))
                .containsEntry(Instant.parse("2026-11-19T23:30:00Z"), createPrice(NIGHT_PRICE))
                .containsEntry(Instant.parse("2026-11-20T05:00:00Z"), createPrice(NIGHT_PRICE))
                .hasSize(12);
    }

    /// The product's tariff groups decide whether the rates can be read, so the slots after now are cached with an empty price, as the slots before now
    /// are.
    @Test
    void defineClassifiedUnitPricesStream_unlistedTariff_cachesAnEmptyPriceForEverySlot_withNoRateRequest() {
        when(octopusEnergy.getProductDetails(FLEXIBLE_PRODUCT_CODE))
                .thenReturn(completedFuture(createProductDetails(FLEXIBLE_PRODUCT_CODE,
                                                                 "Flexible Octopus",
                                                                 false,
                                                                 createVariants(FLEXIBLE_TARIFF_CODE),
                                                                 ImmutableMap.of())));
        TimeSeriesStream<UnitPrice> stream = defineClassifiedStream(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE);
        Instant pastSlot = Instant.parse("2026-11-21T11:30:00Z");
        Instant futureSlot = Instant.parse("2026-11-21T12:30:00Z");
        UnitPrice unpublishedPrice = new UnitPrice(OptionalDouble.empty());

        assertThat(stream.readRange(pastSlot, futureSlot).getNow(null))
                .containsExactly(entry(pastSlot, unpublishedPrice),
                                 entry(Instant.parse("2026-11-21T12:00:00Z"), unpublishedPrice),
                                 entry(futureSlot, unpublishedPrice));
        assertThat(stream.readRange(futureSlot, futureSlot).getNow(null)).containsExactly(entry(futureSlot, unpublishedPrice));

        verify(octopusEnergy, times(1)).getProductDetails(anyString());
        verify(octopusEnergy, never()).region(anyChar());
    }

    @Test
    void defineClassifiedUnitPricesStream_secondReadOfSameRange_makesNoRequest() {
        stubIntelligentGoProduct();
        TimeSeriesStream<UnitPrice> stream = defineClassifiedStream(IOG_PRODUCT_CODE, IOG_TARIFF_CODE);
        Instant from = Instant.parse("2026-11-20T00:00:00Z");
        Instant to = Instant.parse("2026-11-20T23:30:00Z");

        assertThat(stream.readRange(from, to).getNow(null)).hasSize(48);
        assertThat(stream.readRange(from, to).getNow(null)).hasSize(48);

        verify(octopusEnergy, times(1)).getProductDetails(anyString());
        verify(regionService, times(1)).getDayUnitRates(any(), any(), any(), any());
        verify(regionService, times(1)).getNightUnitRates(any(), any(), any(), any());
    }

    @Test
    void defineStandingChargesStream_daySlot_mapsToCoveringCharge() {
        // Daily slots — must be at start-of-day UTC for Resolution.daily() alignment.
        Instant day1 = Instant.parse("2024-01-15T00:00:00Z");
        Instant day2 = Instant.parse("2024-01-16T00:00:00Z");
        when(regionService.getStandingCharges(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of(
                        StandingCharge.builder()
                                      .setValueExcVat(40.0)
                                      .setValueIncVat(42.0)
                                      .setValidFrom(Instant.parse("2024-01-01T00:00:00Z"))
                                      .setValidTo(Instant.parse("2024-01-16T00:00:00Z"))
                                      .build(),
                        StandingCharge.builder()
                                      .setValueExcVat(45.0)
                                      .setValueIncVat(47.25)
                                      .setValidFrom(Instant.parse("2024-01-16T00:00:00Z"))
                                      // empty validTo = open-ended (current charge).
                                      .build())));

        TimeSeriesStream<StandingCharge> stream = OctopusStreams.defineStandingChargesStream(cache, regionService, clock, PRODUCT, TARIFF);
        ImmutableMap<Instant, StandingCharge> result = stream.readRange(day1, day2).getNow(null);

        // day1 (2024-01-15) is covered by the [2024-01-01, 2024-01-16) charge (42.0).
        // day2 (2024-01-16) is covered by the open-ended [2024-01-16, ∞) charge (47.25).
        assertThat(result)
                .hasEntrySatisfying(day1, charge -> assertThat(charge.valueIncVat()).isEqualTo(42.0))
                .hasEntrySatisfying(day2, charge -> assertThat(charge.valueIncVat()).isEqualTo(47.25));
    }

    @Test
    void defineConsumptionStream_readRange_fetchesAndIndexesByIntervalStart() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        when(accountService.getConsumption(eq(MPAN), eq(SERIAL), any(), any()))
                .thenReturn(completedFuture(List.of(
                        consumption("2024-01-15T00:00:00Z", "2024-01-15T00:30:00Z", 0.345),
                        consumption("2024-01-15T00:30:00Z", "2024-01-15T01:00:00Z", 0.422))));

        TimeSeriesStream<ConsumptionRow> stream = OctopusStreams.defineConsumptionStream(cache, accountService, USER, MPAN, SERIAL);
        ImmutableMap<Instant, ConsumptionRow> result = stream.readRange(from, to).getNow(null);

        assertThat(result)
                .hasEntrySatisfying(Instant.parse("2024-01-15T00:00:00Z"), row -> assertThat(row.consumption()).isEqualTo(0.345))
                .hasEntrySatisfying(Instant.parse("2024-01-15T00:30:00Z"), row -> assertThat(row.consumption()).isEqualTo(0.422))
                .hasSize(2);
    }

    @Test
    void defineConsumptionStream_missingSlot_isTombstoned_andNotReFetched() {
        // A consumption slot with no published reading is tombstoned (negative-cached): excluded from the result, but the second read does not re-fetch it.
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");   // two slots; the connector only returns the first
        when(accountService.getConsumption(eq(MPAN), eq(SERIAL), any(), any()))
                .thenReturn(completedFuture(List.of(
                        consumption("2024-01-15T00:00:00Z", "2024-01-15T00:30:00Z", 0.345))));

        TimeSeriesStream<ConsumptionRow> stream = OctopusStreams.defineConsumptionStream(cache, accountService, USER, MPAN, SERIAL);
        assertThat(stream.readRange(from, to).getNow(null)).containsOnlyKeys(Instant.parse("2024-01-15T00:00:00Z"));
        // Second read: both the value slot and the tombstoned empty slot are hits, so the connector is not called again.
        assertThat(stream.readRange(from, to).getNow(null)).containsOnlyKeys(Instant.parse("2024-01-15T00:00:00Z"));

        verify(accountService, times(1)).getConsumption(any(), any(), any(), any());
    }

    @Test
    void defineStandingChargesStream_uncoveredSlot_isTombstoned_andNotReFetched() {
        // A standing-charge stream is only read for settled past days, so a day no published charge covers is tombstoned and not re-requested.
        Instant day = Instant.parse("2024-01-15T00:00:00Z");
        when(regionService.getStandingCharges(eq(PRODUCT), eq(TARIFF), any(), any()))
                .thenReturn(completedFuture(List.of()));   // no charge covers the day

        TimeSeriesStream<StandingCharge> stream = OctopusStreams.defineStandingChargesStream(cache, regionService, clock, PRODUCT, TARIFF);
        assertThat(stream.readRange(day, day).getNow(null)).isEmpty();
        assertThat(stream.readRange(day, day).getNow(null)).isEmpty();

        verify(regionService, times(1)).getStandingCharges(any(), any(), any(), any());
    }

    @Test
    void defineUnitPricesStream_blankProductCode_throws() {
        assertThatThrownBy(() -> OctopusStreams.defineUnitPricesStream(cache,
                                                                       regionService,
                                                                       clock,
                                                                       "",
                                                                       TARIFF,
                                                                       RateSchedule.STANDARD_UNIT_RATES,
                                                                       directExecutor()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("productCode must be non-blank");
    }

    @Test
    void defineClassifiedUnitPricesStream_blankTariffCode_throws() {
        assertThatThrownBy(() -> OctopusStreams.defineClassifiedUnitPricesStream(cache, octopusEnergy, clock, PRODUCT, " ", directExecutor()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tariffCode must be non-blank");
    }

    @Test
    void defineConsumptionStream_blankUserId_throws() {
        assertThatThrownBy(() -> OctopusStreams.defineConsumptionStream(cache, accountService, "", MPAN, SERIAL))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("userId must be non-blank");
    }

    /// Asserts the prices around one night by the clock of `zone`. The slot at `lastDaySlotTime` on `day` and the next slot at `firstDaySlotTime` take the
    /// day price. The first and the last slot of the night between those two day slots take the night price.
    private static void assertBands(TimeSeriesStream<UnitPrice> stream, LocalDate day, ZoneId zone, LocalTime lastDaySlotTime, LocalTime firstDaySlotTime) {
        Instant lastDaySlot = day.atTime(lastDaySlotTime).atZone(zone).toInstant();
        LocalDate nightEndDate = lastDaySlotTime.isBefore(firstDaySlotTime) ? day : day.plusDays(1);
        Instant firstDaySlot = nightEndDate.atTime(firstDaySlotTime).atZone(zone).toInstant();

        assertThat(stream.readRange(lastDaySlot, firstDaySlot).getNow(null))
                .containsEntry(lastDaySlot, createPrice(DAY_PRICE))
                .containsEntry(lastDaySlot.plus(SLOT_LENGTH), createPrice(NIGHT_PRICE))
                .containsEntry(firstDaySlot.minus(SLOT_LENGTH), createPrice(NIGHT_PRICE))
                .containsEntry(firstDaySlot, createPrice(DAY_PRICE));
    }

    private void stubIntelligentGoProduct() {
        stubDayAndNightProduct(IOG_PRODUCT_CODE,
                               IOG_TARIFF_CODE,
                               createProductDetails(IOG_PRODUCT_CODE, "Intelligent Octopus Go", false, ImmutableMap.of(), createVariants(IOG_TARIFF_CODE)));
    }

    private void stubEconomy7Product() {
        stubDayAndNightProduct(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE, createFlexibleProductDetails());
    }

    private void stubDayAndNightProduct(String productCode, String tariffCode, ProductDetails details) {
        when(octopusEnergy.getProductDetails(productCode)).thenReturn(completedFuture(details));
        when(octopusEnergy.region('A')).thenReturn(regionService);
        when(regionService.getDayUnitRates(eq(productCode), eq(tariffCode), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-01-01T00:00:00Z", DAY_PRICE))));
        when(regionService.getNightUnitRates(eq(productCode), eq(tariffCode), any(), any()))
                .thenReturn(completedFuture(List.of(createRate("2026-01-01T00:00:00Z", NIGHT_PRICE))));
    }

    private TimeSeriesStream<UnitPrice> defineStandardUnitPricesStream(TimeSeriesCache timeSeriesCache) {
        return OctopusStreams.defineUnitPricesStream(timeSeriesCache,
                                                     regionService,
                                                     clock,
                                                     PRODUCT,
                                                     TARIFF,
                                                     RateSchedule.STANDARD_UNIT_RATES,
                                                     directExecutor());
    }

    private TimeSeriesStream<UnitPrice> defineClassifiedStream(String productCode, String tariffCode) {
        return OctopusStreams.defineClassifiedUnitPricesStream(cache, octopusEnergy, clock, productCode, tariffCode, directExecutor());
    }

    private static UnitPrice createPrice(double pencePerKwh) {
        return new UnitPrice(OptionalDouble.of(pencePerKwh));
    }

    private static StandardUnitRate rate(String validFrom, String validTo, double valueIncVat) {
        return StandardUnitRate.builder()
                               .setValidFrom(Instant.parse(validFrom))
                               .setValidTo(Instant.parse(validTo))
                               .setValueExcVat(valueIncVat / 1.05)
                               .setValueIncVat(valueIncVat)
                               .build();
    }

    private static StandingCharge createCharge(String validFrom, String validTo, double valueIncVat, String paymentMethod) {
        return StandingCharge.builder()
                             .setValidFrom(Instant.parse(validFrom))
                             .setValidTo(Instant.parse(validTo))
                             .setValueExcVat(valueIncVat)
                             .setValueIncVat(valueIncVat)
                             .setPaymentMethod(paymentMethod)
                             .build();
    }

    private static ConsumptionRow consumption(String intervalStart, String intervalEnd, double kwh) {
        return ConsumptionRow.builder()
                             .setIntervalStart(Instant.parse(intervalStart))
                             .setIntervalEnd(Instant.parse(intervalEnd))
                             .setConsumption(kwh)
                             .build();
    }
}
