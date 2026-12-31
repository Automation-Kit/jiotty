package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableList;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.StandardUnitRate;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.energy.octopus.IntelligentOctopusGoProducts.OFF_PEAK_END;
import static net.yudichev.jiotty.energy.octopus.IntelligentOctopusGoProducts.OFF_PEAK_START;

/// How the rate rows of a tariff with published rates are fetched and turned into [RateSegment]s. Only the rows for every payment method and the
/// {@value OctopusStreams#DIRECT_DEBIT} rows are used.
public enum RateSchedule {
    /// The rows that [OctopusRegionService#getStandardUnitRates] returns, each one segment: one flat price per price-cap period, or one band of a time-of-use
    /// tariff.
    STANDARD_UNIT_RATES {
        @Override
        public CompletableFuture<List<RateSegment>> fetchSegments(OctopusRegionService regionService,
                                                                  String productCode,
                                                                  String tariffCode,
                                                                  Instant from,
                                                                  Instant to,
                                                                  Executor executor) {
            return regionService.getStandardUnitRates(productCode, tariffCode, from, to).thenApplyAsync(rates -> toSegments(rates, to), executor);
        }
    },
    /// The rows that [OctopusRegionService#getDayUnitRates] and [OctopusRegionService#getNightUnitRates] return for an Intelligent Octopus Go tariff: the
    /// night rate applies in the [IntelligentOctopusGoProducts] off-peak window and the day rate outside it.
    INTELLIGENT_GO_DAY_AND_NIGHT_RATES {
        @Override
        public CompletableFuture<List<RateSegment>> fetchSegments(OctopusRegionService regionService,
                                                                  String productCode,
                                                                  String tariffCode,
                                                                  Instant from,
                                                                  Instant to,
                                                                  Executor executor) {
            return fetchBandedSegments(regionService,
                                       productCode,
                                       tariffCode,
                                       from,
                                       to,
                                       OFF_PEAK_START,
                                       OFF_PEAK_END,
                                       IntelligentOctopusGoProducts.ZONE,
                                       executor);
        }
    },
    /// The rows that [OctopusRegionService#getDayUnitRates] and [OctopusRegionService#getNightUnitRates] return for an Economy 7 tariff: the night rate
    /// applies from 00:30 to 07:30 UTC all year, and the day rate outside it.
    ECONOMY_7_DAY_AND_NIGHT_RATES {
        @Override
        public CompletableFuture<List<RateSegment>> fetchSegments(OctopusRegionService regionService,
                                                                  String productCode,
                                                                  String tariffCode,
                                                                  Instant from,
                                                                  Instant to,
                                                                  Executor executor) {
            return fetchBandedSegments(regionService, productCode, tariffCode, from, to, ECONOMY_7_NIGHT_START, ECONOMY_7_NIGHT_END, ECONOMY_7_ZONE, executor);
        }
    };

    /// The start of an Economy 7 tariff's night rate, in [#ECONOMY_7_ZONE]. Octopus describe an Economy 7 smart meter's window in these words: "Your smart
    /// meter will have a fixed off-peak 7 hour period from 00:30 to 07:30", and the timing "is not adjustable". The REST API publishes the day and night
    /// rates but not these hours.
    private static final LocalTime ECONOMY_7_NIGHT_START = LocalTime.of(0, 30);
    /// The end of an Economy 7 tariff's night rate, in [#ECONOMY_7_ZONE], on the day of [#ECONOMY_7_NIGHT_START].
    private static final LocalTime ECONOMY_7_NIGHT_END = LocalTime.of(7, 30);
    /// The time zone of [#ECONOMY_7_NIGHT_START] and [#ECONOMY_7_NIGHT_END]: a smart meter keeps Coordinated Universal Time all year, so the window is 01:30 to
    /// 08:30 by UK summer time.
    private static final ZoneId ECONOMY_7_ZONE = ZoneOffset.UTC;

    /// Fetches the rows over `[from, to]` and returns the segments they make, in time order and not overlapping. A row with no end date makes segments that
    /// are [RateSegment#openEnded()], the last of which ends at `to`. Where no row covers a stretch of time, no segment does.
    ///
    /// @param executor the executor that turns the rows into segments
    public abstract CompletableFuture<List<RateSegment>> fetchSegments(OctopusRegionService regionService,
                                                                       String productCode,
                                                                       String tariffCode,
                                                                       Instant from,
                                                                       Instant to,
                                                                       Executor executor);

    private static List<RateSegment> toSegments(List<StandardUnitRate> rates, Instant to) {
        NavigableMap<Instant, StandardUnitRate> ratesByStart = indexDirectDebitRates(rates);
        ImmutableList.Builder<RateSegment> segments = ImmutableList.builderWithExpectedSize(ratesByStart.size());
        for (StandardUnitRate rate : ratesByStart.values()) {
            Instant end = rate.validTo().orElse(to);
            if (end.isAfter(rate.validFrom())) {
                segments.add(new RateSegment(rate.validFrom(), end, rate.valueIncVat(), rate.validTo().isEmpty()));
            }
        }
        return segments.build();
    }

    private static CompletableFuture<List<RateSegment>> fetchBandedSegments(OctopusRegionService regionService,
                                                                            String productCode,
                                                                            String tariffCode,
                                                                            Instant from,
                                                                            Instant to,
                                                                            LocalTime nightStart,
                                                                            LocalTime nightEnd,
                                                                            ZoneId zone,
                                                                            Executor executor) {
        return regionService.getDayUnitRates(productCode, tariffCode, from, to)
                            .thenCombineAsync(regionService.getNightUnitRates(productCode, tariffCode, from, to),
                                              (dayRates, nightRates) -> toBandedSegments(dayRates, nightRates, from, to, nightStart, nightEnd, zone),
                                              executor);
    }

    /// Splits `[from, to)` at every start and end of every row and of the night window, which runs from `nightStart` to `nightEnd` in `zone`. Each piece is
    /// priced with the night or day row that covers its start.
    private static List<RateSegment> toBandedSegments(List<StandardUnitRate> dayRates,
                                                      List<StandardUnitRate> nightRates,
                                                      Instant from,
                                                      Instant to,
                                                      LocalTime nightStart,
                                                      LocalTime nightEnd,
                                                      ZoneId zone) {
        NavigableMap<Instant, StandardUnitRate> dayRatesByStart = indexDirectDebitRates(dayRates);
        NavigableMap<Instant, StandardUnitRate> nightRatesByStart = indexDirectDebitRates(nightRates);
        NavigableSet<Instant> boundaries = new TreeSet<>();
        boundaries.add(from);
        LocalDate lastDate = to.atZone(zone).toLocalDate();
        for (LocalDate date = from.atZone(zone).toLocalDate(); !date.isAfter(lastDate); date = date.plusDays(1)) {
            addIfInside(boundaries, date.atTime(nightEnd).atZone(zone).toInstant(), from, to);
            addIfInside(boundaries, date.atTime(nightStart).atZone(zone).toInstant(), from, to);
        }
        addRateBoundaries(boundaries, dayRatesByStart, from, to);
        addRateBoundaries(boundaries, nightRatesByStart, from, to);

        ImmutableList.Builder<RateSegment> segments = ImmutableList.builderWithExpectedSize(boundaries.size());
        Instant start = boundaries.pollFirst();
        while (start != null) {
            Instant nextBoundary = boundaries.pollFirst();
            Instant end = nextBoundary == null ? to : nextBoundary;
            boolean night = OctopusPriceSlots.isInDailyWindow(start.atZone(zone).toLocalTime(), nightStart, nightEnd);
            StandardUnitRate rate = covering(night ? nightRatesByStart : dayRatesByStart, start);
            if (rate != null) {
                segments.add(new RateSegment(start, end, rate.valueIncVat(), rate.validTo().isEmpty()));
            }
            start = nextBoundary;
        }
        return segments.build();
    }

    private static NavigableMap<Instant, StandardUnitRate> indexDirectDebitRates(List<StandardUnitRate> rates) {
        return OctopusStreams.indexDirectDebitRowsByStart(rates, StandardUnitRate::validFrom, StandardUnitRate::paymentMethod);
    }

    private static void addRateBoundaries(NavigableSet<Instant> boundaries,
                                          NavigableMap<Instant, StandardUnitRate> ratesByStart,
                                          Instant from,
                                          Instant to) {
        for (StandardUnitRate rate : ratesByStart.values()) {
            addIfInside(boundaries, rate.validFrom(), from, to);
            rate.validTo().ifPresent(end -> addIfInside(boundaries, end, from, to));
        }
    }

    private static void addIfInside(NavigableSet<Instant> boundaries, Instant instant, Instant from, Instant to) {
        if (instant.isAfter(from) && instant.isBefore(to)) {
            boundaries.add(instant);
        }
    }

    /// @return the rate that covers `instant`, `null` when none does
    private static @Nullable StandardUnitRate covering(NavigableMap<Instant, StandardUnitRate> ratesByStart, Instant instant) {
        Map.Entry<Instant, StandardUnitRate> entry = ratesByStart.floorEntry(instant);
        if (entry == null) {
            return null;
        }
        StandardUnitRate rate = entry.getValue();
        Instant end = rate.validTo().orElse(null);
        return end == null || instant.isBefore(end) ? rate : null;
    }

    /// The price over a stretch of time.
    ///
    /// @param from      the segment's start, inclusive
    /// @param to        the segment's end, exclusive
    /// @param price     the price in pence per kWh including VAT for a customer who pays by direct debit
    /// @param openEnded `true` if the segment was cut from a row with no end date. Octopus can still end such a row, so the price of a slot after now under
    ///                  the segment is not final, whatever the segment's own end.
    public record RateSegment(Instant from, Instant to, double price, boolean openEnded) {
        public RateSegment {
            checkNotNull(from);
            checkNotNull(to);
        }
    }
}
