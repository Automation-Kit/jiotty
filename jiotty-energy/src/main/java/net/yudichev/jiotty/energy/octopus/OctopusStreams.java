package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSortedMap;
import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
import net.yudichev.jiotty.connector.octopusenergy.MpanRegionResolver;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountService;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.OctopusRegionService;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.StandardUnitRate;
import net.yudichev.jiotty.connector.octopusenergy.StandingCharge;
import net.yudichev.jiotty.energy.octopus.RateSchedule.RateSegment;
import net.yudichev.jiotty.timeseriescache.Resolution;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache.Scope;
import net.yudichev.jiotty.timeseriescache.TimeSeriesStream;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Predicate;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.CompletableFuture.completedFuture;

/// Factory methods that register Octopus-data [TimeSeriesStream] handles on a [TimeSeriesCache]. Each method packages one ranged Octopus endpoint behind a
/// typed, cache-backed stream so a single fetch services every cache miss in the requested range, and subsequent reads hit the cache.
///
/// Three streams are exposed:
///
/// - **`octopus.unit-prices:<productCode>:<tariffCode>`** — region-scoped, half-hourly, [UnitPrice], read through [RateSchedule]. Region is derived from
/// the tariff code's trailing letter ([MpanRegionResolver] shape). [#defineUnitPricesStream] and [#defineClassifiedUnitPricesStream] are two handles on
/// the `octopus.unit-prices` stream.
/// - **`octopus.standing:<productCode>:<tariffCode>`** — region-scoped, daily, [StandingCharge]. Each cached day-slot is the standing charge whose `[validFrom,
/// validTo)` window contains the slot's start instant.
/// - **`octopus.consumption:<mpan>:<meterSerial>`** — user-scoped, half-hourly, [ConsumptionRow].
public final class OctopusStreams {
    /// Octopus' name for the payment method of the rows that give the prices charged to a customer who pays by direct debit.
    public static final String DIRECT_DEBIT = "DIRECT_DEBIT";
    private static final Duration HALF_HOUR = Duration.ofMinutes(30);
    private static final Duration ONE_DAY = Duration.ofDays(1);
    // Cache schema versions for the Octopus connector DTOs cached by these streams. The DTOs live in jiotty-connector-octopusenergy, which must not depend on
    // the cache module to carry a @CacheSchemaVersion, so the version is declared here at stream-definition. Bump a DTO's version when:
    // - the DTO's serialised shape changes, such as a renamed, removed or retyped field;
    // - the mapping from response rows to slots changes.
    // The old cached rows then recompute, and are never decoded with the new shape or mapping. Each DTO's version is independent of the others.
    private static final int STANDING_CHARGES_SCHEMA_VERSION = 2;
    private static final int CONSUMPTION_SCHEMA_VERSION = 1;
    private static final TypeToken<UnitPrice> UNIT_PRICE_TYPE = TypeToken.of(UnitPrice.class);
    private static final TypeToken<StandingCharge> STANDING_CHARGE_TYPE = TypeToken.of(StandingCharge.class);
    private static final TypeToken<ConsumptionRow> CONSUMPTION_ROW_TYPE = TypeToken.of(ConsumptionRow.class);
    private static final Optional<UnitPrice> UNPUBLISHED_PRICE = Optional.of(new UnitPrice(OptionalDouble.empty()));

    private OctopusStreams() {
    }

    /// Defines the `octopus.unit-prices:<productCode>:<tariffCode>` stream on `cache`, reading its missing slots with `rateSchedule`. Each half-hour slot
    /// maps to the price of the [RateSegment] that covers the slot. A slot that no segment covers is left absent, so a later read requests it again.
    /// Octopus may still publish the rate of such a slot. The map that [TimeSeriesStream#readRange] returns has no entry for a slot that starts after
    /// `timeProvider`'s current instant under a segment that is [RateSegment#openEnded()], because Octopus can still end its rate before the slot.
    ///
    /// @param regionService the Octopus API of the tariff's region. This static factory takes the service as an argument because the factory serves
    ///                      components that each hold the service of their own region.
    /// @param timeProvider  read at every fetch, which runs long after the stream is defined
    /// @param executor      the executor that turns the fetched rows into prices. This static factory takes the executor as an argument because the
    ///                      factory serves components that each own an executor.
    /// @return a handle on the stream
    public static TimeSeriesStream<UnitPrice> defineUnitPricesStream(TimeSeriesCache cache,
                                                                     OctopusRegionService regionService,
                                                                     CurrentDateTimeProvider timeProvider,
                                                                     String productCode,
                                                                     String tariffCode,
                                                                     RateSchedule rateSchedule,
                                                                     Executor executor) {
        checkNotNull(regionService, "regionService");
        checkNotNull(rateSchedule, "rateSchedule");
        checkNotNull(executor, "executor");
        char regionLetter = validateRegionScopedArgs(cache, timeProvider, productCode, tariffCode);
        return defineUnitPricesStreamComputedBy(cache,
                                                regionLetter,
                                                productCode,
                                                tariffCode,
                                                slots -> fetchUnitPrices(regionService, rateSchedule, timeProvider, productCode, tariffCode, slots, executor));
    }

    /// Defines the `octopus.unit-prices:<productCode>:<tariffCode>` stream on `cache`, reading its missing slots with the [RateSchedule] of the tariff's
    /// kind. Only on a cache miss does the stream fetch the product's details with [OctopusEnergy#getProductDetails]. From those details it determines which
    /// published rates price the tariff.
    ///
    /// For a tariff whose rates can be read, the stream maps the slots as [#defineUnitPricesStream] does. Octopus list some tariffs in none of the
    /// single-register, dual-register and four-rate electricity tariff groups. For such a tariff, the stream caches an empty price for every requested
    /// slot, the slots after now included. The product's tariff groups decide whether the rates can be read, for later slots as for earlier ones.
    ///
    /// @param octopusEnergy the Octopus connector that fetches the product's details and rates. This static factory takes the connector as an argument
    ///                      because the factory serves components that each hold a connector of their own.
    /// @param timeProvider  read at every fetch, which runs long after the stream is defined
    /// @param executor      the executor that classifies the tariff and turns the fetched rows into prices. This static factory takes the executor as an
    ///                      argument because the factory serves components that each own an executor.
    /// @return a handle on the stream
    public static TimeSeriesStream<UnitPrice> defineClassifiedUnitPricesStream(TimeSeriesCache cache,
                                                                               OctopusEnergy octopusEnergy,
                                                                               CurrentDateTimeProvider timeProvider,
                                                                               String productCode,
                                                                               String tariffCode,
                                                                               Executor executor) {
        checkNotNull(octopusEnergy, "octopusEnergy");
        checkNotNull(executor, "executor");
        char regionLetter = validateRegionScopedArgs(cache, timeProvider, productCode, tariffCode);
        return defineUnitPricesStreamComputedBy(cache,
                                                regionLetter,
                                                productCode,
                                                tariffCode,
                                                slots -> octopusEnergy.getProductDetails(productCode)
                                                                      .thenComposeAsync(details -> fetchClassifiedUnitPrices(octopusEnergy,
                                                                                                                             details,
                                                                                                                             regionLetter,
                                                                                                                             timeProvider,
                                                                                                                             productCode,
                                                                                                                             tariffCode,
                                                                                                                             slots,
                                                                                                                             executor),
                                                                                        executor));
    }

    private static CompletableFuture<Map<Instant, Optional<UnitPrice>>> fetchClassifiedUnitPrices(OctopusEnergy octopusEnergy,
                                                                                                  ProductDetails details,
                                                                                                  char regionLetter,
                                                                                                  CurrentDateTimeProvider timeProvider,
                                                                                                  String productCode,
                                                                                                  String tariffCode,
                                                                                                  SortedSet<Instant> slots,
                                                                                                  Executor executor) {
        return OctopusTariffKinds.classify(details, tariffCode)
                                 .publishedRateSchedule()
                                 .map(rateSchedule -> fetchUnitPrices(octopusEnergy.region(regionLetter),
                                                                      rateSchedule,
                                                                      timeProvider,
                                                                      productCode,
                                                                      tariffCode,
                                                                      slots,
                                                                      executor))
                                 .orElseGet(() -> completedFuture(mapEverySlotToUnpublishedPrice(slots)));
    }

    private static TimeSeriesStream<UnitPrice> defineUnitPricesStreamComputedBy(
            TimeSeriesCache cache,
            char regionLetter,
            String productCode,
            String tariffCode,
            Function<SortedSet<Instant>, CompletableFuture<Map<Instant, Optional<UnitPrice>>>> slotsComputation) {
        return cache.defineStream("octopus.unit-prices:" + productCode + ":" + tariffCode,
                                  Scope.region(String.valueOf(regionLetter)),
                                  Resolution.halfHourly(),
                                  UNIT_PRICE_TYPE,
                                  slotsComputation);
    }

    private static CompletableFuture<Map<Instant, Optional<UnitPrice>>> fetchUnitPrices(OctopusRegionService regionService,
                                                                                        RateSchedule rateSchedule,
                                                                                        CurrentDateTimeProvider timeProvider,
                                                                                        String productCode,
                                                                                        String tariffCode,
                                                                                        SortedSet<Instant> slots,
                                                                                        Executor executor) {
        return rateSchedule.fetchSegments(regionService, productCode, tariffCode, slots.first(), slots.last().plus(HALF_HOUR), executor)
                           .thenApply(segments -> mapSlotsToCoveringWindow(slots,
                                                                           indexByStart(segments),
                                                                           IndexedRateSegment::to,
                                                                           IndexedRateSegment::openEnded,
                                                                           IndexedRateSegment::price,
                                                                           timeProvider.currentInstant(),
                                                                           false));
    }

    /// @return the segments by their start, each with the [UnitPrice] of the slots that the segment covers
    private static NavigableMap<Instant, IndexedRateSegment> indexByStart(List<RateSegment> segments) {
        // mapSlotsToCoveringWindow finds each slot's row with one floorEntry on a NavigableMap, the form that the standing charges' rows take too. Indexing
        // the few segments of a range costs O(segments log segments); a merge walk for segments alone would be a second copy of the slot mapping.
        var segmentsByStartBuilder = ImmutableSortedMap.<Instant, IndexedRateSegment>naturalOrder();
        for (RateSegment segment : segments) {
            segmentsByStartBuilder.put(segment.from(),
                                       new IndexedRateSegment(segment.to(),
                                                              segment.openEnded(),
                                                              Optional.of(new UnitPrice(OptionalDouble.of(segment.price())))));
        }
        return segmentsByStartBuilder.buildOrThrow();
    }

    /// @return an empty price for every slot of `slots`
    private static Map<Instant, Optional<UnitPrice>> mapEverySlotToUnpublishedPrice(SortedSet<Instant> slots) {
        var pricesBySlot = ImmutableMap.<Instant, Optional<UnitPrice>>builderWithExpectedSize(slots.size());
        for (Instant slot : slots) {
            pricesBySlot.put(slot, UNPUBLISHED_PRICE);
        }
        return pricesBySlot.build();
    }

    /// Returns a handle on the `octopus.standing:<productCode>:<tariffCode>` stream backed by [OctopusRegionService#getStandingCharges]. Each daily
    /// slot maps to whichever returned charge's `[validFrom, validTo)` window contains the slot's start instant. Only rows whose payment method is empty or
    /// {@value #DIRECT_DEBIT} are used. A slot that no returned charge covers is cached as empty, since this stream is read only for past days, whose
    /// charges Octopus have already published. A slot that starts after `timeProvider`'s current
    /// instant and falls under a charge with no end date is left absent, because Octopus can still end that charge before the slot.
    ///
    /// @param regionService the Octopus API of the tariff's region. This static factory takes the service as an argument because the factory serves
    ///                      components that each hold the service of their own region.
    /// @param timeProvider  read at every fetch, which runs long after the stream is defined
    public static TimeSeriesStream<StandingCharge> defineStandingChargesStream(TimeSeriesCache cache,
                                                                               OctopusRegionService regionService,
                                                                               CurrentDateTimeProvider timeProvider,
                                                                               String productCode,
                                                                               String tariffCode) {
        checkNotNull(regionService, "regionService");
        char regionLetter = validateRegionScopedArgs(cache, timeProvider, productCode, tariffCode);
        return cache.defineStream(
                "octopus.standing:" + productCode + ":" + tariffCode,
                Scope.region(String.valueOf(regionLetter)),
                Resolution.daily(),
                STANDING_CHARGE_TYPE,
                STANDING_CHARGES_SCHEMA_VERSION,
                missingSlots -> regionService.getStandingCharges(productCode, tariffCode, missingSlots.first(), missingSlots.last().plus(ONE_DAY))
                                             .thenApply(charges -> mapSlotsToCoveringWindow(missingSlots,
                                                                                            indexDirectDebitRowsByStart(charges,
                                                                                                                        StandingCharge::validFrom,
                                                                                                                        StandingCharge::paymentMethod),
                                                                                            charge -> charge.validTo().orElse(null),
                                                                                            charge -> charge.validTo().isEmpty(),
                                                                                            Optional::of,
                                                                                            timeProvider.currentInstant(),
                                                                                            true)));
    }

    /// Returns a handle on the `octopus.consumption:<mpan>:<meterSerial>` stream backed by [OctopusAccountService#getConsumption]. The stream is
    /// scoped to the supplied `userId` since consumption data is per-account. A requested slot with no matching consumption row is negative-cached as a
    /// tombstone, so a later call does not request the slot again. This stream is read only for settled past days, so a slot with no published reading is
    /// definitively empty.
    ///
    /// @param accountService the Octopus API of the user's account. This static factory takes the service as an argument because the factory serves
    ///                       components that each hold the service of their own account.
    public static TimeSeriesStream<ConsumptionRow> defineConsumptionStream(TimeSeriesCache cache,
                                                                           OctopusAccountService accountService,
                                                                           String userId,
                                                                           String mpan,
                                                                           String meterSerial) {
        checkNotNull(cache, "cache");
        checkNotNull(accountService, "accountService");
        checkArgument(userId != null && !userId.isBlank(), "userId must be non-blank");
        checkArgument(mpan != null && !mpan.isBlank(), "mpan must be non-blank");
        checkArgument(meterSerial != null && !meterSerial.isBlank(), "meterSerial must be non-blank");
        return cache.defineStream(
                "octopus.consumption:" + mpan + ":" + meterSerial,
                Scope.user(userId),
                Resolution.halfHourly(),
                CONSUMPTION_ROW_TYPE,
                CONSUMPTION_SCHEMA_VERSION,
                slots -> accountService.getConsumption(mpan, meterSerial, slots.first(), slots.last().plus(HALF_HOUR))
                                       .thenApply(rows -> indexByTombstoningMisses(slots, rows, ConsumptionRow::intervalStart)));
    }

    /// Checks the arguments shared by the region-scoped streams and returns [OctopusTariffCode#region] of `tariffCode`.
    private static char validateRegionScopedArgs(TimeSeriesCache cache, CurrentDateTimeProvider timeProvider, String productCode, String tariffCode) {
        checkNotNull(cache, "cache");
        checkNotNull(timeProvider, "timeProvider");
        checkArgument(productCode != null && !productCode.isBlank(), "productCode must be non-blank");
        checkArgument(tariffCode != null && !tariffCode.isBlank(), "tariffCode must be non-blank");
        return OctopusTariffCode.region(tariffCode);
    }

    /// Builds a `slot → Optional<value>` map by indexing each returned row by its `slotKeyExtractor`, then resolving every requested slot: a slot with a
    /// matching row carries [Optional#of] that row; a requested slot with no matching row carries [Optional#empty] — a negative-cache tombstone, so the slot is
    /// not re-requested. Rows whose key falls outside `slots` are dropped.
    private static <T> Map<Instant, Optional<T>> indexByTombstoningMisses(SortedSet<Instant> slots, List<T> rows, Function<T, Instant> slotKeyExtractor) {
        // Seed every requested slot with a tombstone, then overwrite each slot that a row's key matches. One map costs O(slots + rows). After seeding, the
        // result's keys are the requested slots. replace() therefore updates a seeded slot in one O(1) lookup, and does nothing for a row whose key is not a
        // requested slot.
        var result = HashMap.<Instant, Optional<T>>newHashMap(slots.size());
        for (Instant slot : slots) {
            result.put(slot, Optional.empty());
        }
        for (T row : rows) {
            result.replace(slotKeyExtractor.apply(row), Optional.of(row));
        }
        return result;
    }

    /// Maps each requested slot to the cached value of the row whose `[start, end)` window contains it. Each slot is found with one floor lookup in
    /// `rowsByStart`. A covered slot carries the value that `cachedValueMapper` gives its row, except a slot after `now` under a row that `openEndedCheck`
    /// accepts, which is omitted. A slot that no row covers carries [Optional#empty] when `tombstoneMisses` is true, and is omitted when it is false.
    ///
    /// @param <T>                    the row type: [IndexedRateSegment] or [StandingCharge]
    /// @param <V>                    the cached value type
    /// @param rowsByStart            the rows by their start; their windows must not overlap
    /// @param validToExclusiveGetter the row's end, exclusive; null when the row covers every later slot
    /// @param openEndedCheck         returns `true` if Octopus gave the row no end date. Octopus can still end such a row, so the row's price for a slot
    ///                               after `now` is not final.
    private static <T, V> Map<Instant, Optional<V>> mapSlotsToCoveringWindow(SortedSet<Instant> requestedMissingSlots,
                                                                             NavigableMap<Instant, T> rowsByStart,
                                                                             Function<T, @Nullable Instant> validToExclusiveGetter,
                                                                             Predicate<T> openEndedCheck,
                                                                             Function<T, Optional<V>> cachedValueMapper,
                                                                             Instant now,
                                                                             boolean tombstoneMisses) {
        var result = HashMap.<Instant, Optional<V>>newHashMap(requestedMissingSlots.size());
        for (Instant slot : requestedMissingSlots) {
            Map.Entry<Instant, T> coveringEntry = rowsByStart.floorEntry(slot);
            boolean covered = false;
            if (coveringEntry != null) {
                Instant end = validToExclusiveGetter.apply(coveringEntry.getValue());
                covered = end == null || slot.isBefore(end);
            }
            if (!covered) {
                if (tombstoneMisses) {
                    result.put(slot, Optional.empty());
                }
            } else if (!slot.isAfter(now) || !openEndedCheck.test(coveringEntry.getValue())) {
                result.put(slot, cachedValueMapper.apply(coveringEntry.getValue()));
            }
        }
        return result;
    }

    /// @param <T>  the row type: [StandardUnitRate] or [StandingCharge]
    /// @param rows the rows to index; the windows of the rows for which [#appliesToDirectDebit] returns `true` must not overlap
    /// @return a map with one entry per row for which [#appliesToDirectDebit] returns `true`:
    /// - the key is the row's start, which `validFromGetter` returns;
    /// - the value is the row.
    static <T> NavigableMap<Instant, T> indexDirectDebitRowsByStart(List<T> rows,
                                                                    Function<T, Instant> validFromGetter,
                                                                    Function<T, Optional<String>> paymentMethodGetter) {
        // The index by start turns each slot's lookup of its covering row into one floorEntry, O(log rows), where a scan would be O(rows) per slot.
        NavigableMap<Instant, T> rowsByStart = new TreeMap<>();
        for (T row : rows) {
            if (appliesToDirectDebit(paymentMethodGetter.apply(row).orElse(null))) {
                rowsByStart.put(validFromGetter.apply(row), row);
            }
        }
        return rowsByStart;
    }

    /// Whether a rate or standing-charge row with this `paymentMethod` is the row whose price a customer paying by direct debit is charged: a row for every
    /// payment method or a {@value #DIRECT_DEBIT} one. Octopus price some tariffs per payment method and return a row for each over the same window.
    ///
    /// @param paymentMethod the row's payment method, `null` for a row that applies to every payment method
    private static boolean appliesToDirectDebit(@Nullable String paymentMethod) {
        return paymentMethod == null || paymentMethod.equals(DIRECT_DEBIT);
    }

    /// A [RateSegment] without its start, which is the key of the map that [#indexByStart] builds.
    ///
    /// @param to        the segment's end, exclusive
    /// @param openEnded `true` if the segment was cut from a row with no end date, so that the price of a slot after now under the segment is not final
    /// @param price     the price of each slot that the segment covers, in the form that the stream caches
    private record IndexedRateSegment(Instant to, boolean openEnded, Optional<UnitPrice> price) {
        private IndexedRateSegment {
            checkNotNull(to);
            checkNotNull(price);
        }
    }
}
