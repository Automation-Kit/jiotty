package net.yudichev.jiotty.energy.octopus;

import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.energy.octopus.RateSchedule.RateSegment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.energy.octopus.OctopusStreams.DIRECT_DEBIT;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.ECONOMY_7_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestRates.createRate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RateScheduleTest {

    @Mock
    private OctopusRegionService regionService;

    @Test
    void standardUnitRates_keepTheDirectDebitRow_andEndAnOpenEndedOneAtTheRangeEnd() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-12-06T00:00:00Z");
        when(regionService.getStandardUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-09-30T23:00:00Z", 26.554, DIRECT_DEBIT),
                                                    createRate("2026-09-30T23:00:00Z", 28.0484, "NON_DIRECT_DEBIT"))));

        assertThat(fetch(RateSchedule.STANDARD_UNIT_RATES, from, to))
                .containsExactly(new RateSegment(Instant.parse("2026-09-30T23:00:00Z"), to, 26.554, true));
    }

    @Test
    void standardUnitRates_aRowWithAnEnd_isNotOpenEnded() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-11-21T01:00:00Z");
        when(regionService.getStandardUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-21T00:00:00Z", "2026-11-21T00:30:00Z", 20.1),
                                                    createRate("2026-11-21T00:30:00Z", "2026-11-21T01:00:00Z", 21.2))));

        assertThat(fetch(RateSchedule.STANDARD_UNIT_RATES, from, to))
                .containsExactly(new RateSegment(from, Instant.parse("2026-11-21T00:30:00Z"), 20.1, false),
                                 new RateSegment(Instant.parse("2026-11-21T00:30:00Z"), to, 21.2, false));
    }

    @Test
    void standardUnitRates_noRows_makeNoSegments() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-11-22T00:00:00Z");
        when(regionService.getStandardUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to)).thenReturn(completedFuture(List.of()));

        assertThat(fetch(RateSchedule.STANDARD_UNIT_RATES, from, to)).isEmpty();
    }

    @Test
    void standardUnitRates_aRowThatEndsWhereItStarts_makesNoSegment() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-11-22T00:00:00Z");
        when(regionService.getStandardUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-21T00:00:00Z", "2026-11-21T00:00:00Z", 26.554))));

        assertThat(fetch(RateSchedule.STANDARD_UNIT_RATES, from, to)).isEmpty();
    }

    /// Every piece cut from the open-ended rows is open-ended, the ones that end at a window boundary included.
    @Test
    void intelligentGoDayAndNightRates_layTheNightRateOnTheOffPeakWindow() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-11-22T00:00:00Z");
        stubDayAndNightRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to, "2026-11-05T00:00:00Z");

        assertThat(fetch(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES, from, to)).containsExactly(
                new RateSegment(from, Instant.parse("2026-11-21T05:30:00Z"), 9.9, true),
                new RateSegment(Instant.parse("2026-11-21T05:30:00Z"), Instant.parse("2026-11-21T23:30:00Z"), 34.12, true),
                new RateSegment(Instant.parse("2026-11-21T23:30:00Z"), to, 9.9, true));
    }

    @Test
    void intelligentGoDayAndNightRates_followUkClockTime_inSummer() {
        Instant from = Instant.parse("2026-07-01T00:00:00Z");
        Instant to = Instant.parse("2026-07-01T06:00:00Z");
        stubDayAndNightRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to, "2026-01-01T00:00:00Z");

        assertThat(fetch(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES, from, to))
                .containsExactly(new RateSegment(from, Instant.parse("2026-07-01T04:30:00Z"), 9.9, true),
                                 new RateSegment(Instant.parse("2026-07-01T04:30:00Z"), to, 34.12, true));
    }

    @Test
    void intelligentGoDayAndNightRates_splitABandWhereTheRateChanges() {
        Instant from = Instant.parse("2026-12-31T23:30:00Z");
        Instant to = Instant.parse("2027-01-01T01:00:00Z");
        when(regionService.getDayUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-05T00:00:00Z", 34.12))));
        when(regionService.getNightUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-05T00:00:00Z", "2027-01-01T00:00:00Z", 9.9),
                                                    createRate("2027-01-01T00:00:00Z", 8.5))));

        assertThat(fetch(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES, from, to))
                .containsExactly(new RateSegment(from, Instant.parse("2027-01-01T00:00:00Z"), 9.9, false),
                                 new RateSegment(Instant.parse("2027-01-01T00:00:00Z"), to, 8.5, true));
    }

    /// The night row ends at 02:00 with no successor, and the day row starts only at 06:00, so neither the rest of the night nor the start of the day has a
    /// segment.
    @Test
    void intelligentGoDayAndNightRates_makeNoSegmentWhereNoRowCovers() {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-11-22T00:00:00Z");
        when(regionService.getDayUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-21T06:00:00Z", 34.12))));
        when(regionService.getNightUnitRates(IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to))
                .thenReturn(completedFuture(List.of(createRate("2026-11-05T00:00:00Z", "2026-11-21T02:00:00Z", 9.9))));

        assertThat(fetch(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES, from, to)).containsExactly(
                new RateSegment(from, Instant.parse("2026-11-21T02:00:00Z"), 9.9, false),
                new RateSegment(Instant.parse("2026-11-21T06:00:00Z"), Instant.parse("2026-11-21T23:30:00Z"), 34.12, true));
    }

    /// The window is 00:30 to 07:30 UTC in winter and in summer, when it is 01:30 to 08:30 by the UK clock.
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-21", "2026-07-01"})
    void economy7DayAndNightRates_layTheNightRateFrom0030To0730Utc(String date) {
        LocalDate day = LocalDate.parse(date);
        Instant from = day.atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = from.plus(Duration.ofDays(1));
        Instant nightStart = day.atTime(0, 30).toInstant(ZoneOffset.UTC);
        Instant nightEnd = day.atTime(7, 30).toInstant(ZoneOffset.UTC);
        stubDayAndNightRates(FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE, from, to, "2026-01-01T00:00:00Z");

        assertThat(fetch(RateSchedule.ECONOMY_7_DAY_AND_NIGHT_RATES, FLEXIBLE_PRODUCT_CODE, ECONOMY_7_TARIFF_CODE, from, to)).containsExactly(
                new RateSegment(from, nightStart, 34.12, true),
                new RateSegment(nightStart, nightEnd, 9.9, true),
                new RateSegment(nightEnd, to, 34.12, true));
    }

    private void stubDayAndNightRates(String productCode, String tariffCode, Instant from, Instant to, String ratesFrom) {
        when(regionService.getDayUnitRates(productCode, tariffCode, from, to)).thenReturn(completedFuture(List.of(createRate(ratesFrom, 34.12))));
        when(regionService.getNightUnitRates(productCode, tariffCode, from, to)).thenReturn(completedFuture(List.of(createRate(ratesFrom, 9.9))));
    }

    private List<RateSegment> fetch(RateSchedule schedule, Instant from, Instant to) {
        return fetch(schedule, IOG_PRODUCT_CODE, IOG_TARIFF_CODE, from, to);
    }

    private List<RateSegment> fetch(RateSchedule schedule, String productCode, String tariffCode, Instant from, Instant to) {
        CompletableFuture<List<RateSegment>> segments = schedule.fetchSegments(regionService, productCode, tariffCode, from, to, directExecutor());
        assertThat(segments).succeedsWithin(Duration.ZERO);
        return segments.getNow(null);
    }
}
