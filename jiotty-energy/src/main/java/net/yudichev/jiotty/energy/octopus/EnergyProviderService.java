package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
import net.yudichev.jiotty.connector.octopusenergy.CostedReading;
import net.yudichev.jiotty.connector.octopusenergy.Product;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.StandingCharge;
import net.yudichev.jiotty.energy.EnergyPriceService;
import net.yudichev.jiotty.energy.PriceProfile;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/// An [EnergyPriceService] for one account with one provider. Beyond the prices, it publishes the account's authentication state and details, and returns
/// the provider's data from the `query*` methods and [#latestConsumptionInstant].
///
/// Beyond the shutdown contract of [EnergyPriceService], from the moment its shutdown begins:
/// - [#subscribeToAuthState] and [#subscribeToAccountDetails] deliver nothing to their consumer and return a [Closeable] that does nothing;
/// - [#queryConsumption], [#queryUnitPrices], [#queryStandingCharges], [#queryProducts], [#queryProductDetails], [#queryCostedConsumption],
///   [#queryLatestCostedReading], [#querySupplierSmartCharging] and [#latestConsumptionInstant] return a future that never completes.
///
/// A caller that may hold the service while its shutdown begins must bound each wait on such a future, for example with a timeout. That caller must not
/// share such a future with a later call, whether by caching the future or by letting a later call join a query that is still in flight.
///
/// @implSpec A slot-level cache backs the `query*` methods over time-series data: [#queryConsumption], [#queryUnitPrices] and [#queryStandingCharges].
/// Historical slots, once fetched, are served from cache forever after, so repeated or overlapping queries only ever hit the provider for slots not yet
/// cached. Implementations MUST NOT expose any path that fetches this data past that cache, with one exception. For a tariff with published rates, the
/// forward [PriceProfile] delivered through [EnergyPriceService#subscribeToPrices] fetches the tariff's few rate rows directly. A rate with no end date
/// covers future slots, and the cache must never hold those slots as final. That retrieval returns prices for the slots ahead, never rows for a slot that the
/// cache holds as settled. [#queryCostedConsumption] and [#queryLatestCostedReading] MUST NOT be served from a cache. The provider prices a
/// reading some hours after the reading arrives. A cache would hold an unpriced reading as settled. [#querySupplierSmartCharging] MUST NOT be served from a
/// cache either: its answer changes as soon as the customer turns the provider's smart charging on or off.
public interface EnergyProviderService extends EnergyPriceService {
    /// Subscribes to authentication-state changes for the account's credentials. The current state is delivered to the new subscriber immediately. The
    /// returned [Closeable] cancels the subscription.
    Closeable subscribeToAuthState(Consumer<AuthState> consumer);

    /// Subscribes to the account's details ([AccountFetchResult]). The latest result is delivered to the new subscriber immediately; before any result is
    /// available, nothing is delivered. The returned [Closeable] cancels the subscription.
    Closeable subscribeToAccountDetails(Consumer<AccountFetchResult> consumer);

    /// Returns the account's half-hourly electricity consumption over `[from, to]` for one meter, keyed by slot start in chronological order. Slots the
    /// provider has no reading for are absent from the map.
    ///
    /// @param userId      caller's stable user id, used only as the cache scope key for this account's rows (the credentials are the implementation's own)
    /// @param mpan        the meter point's MPAN
    /// @param meterSerial the meter's serial number
    /// @param from        first slot start (inclusive)
    /// @param to          last slot start (inclusive)
    CompletableFuture<ImmutableMap<Instant, ConsumptionRow>> queryConsumption(String userId, String mpan, String meterSerial, Instant from, Instant to);

    /// Each slot's price is the tariff's standard unit rate or, on a tariff with day and night rates, its night rate inside the tariff's night window and
    /// its day rate outside it. Where Octopus price the tariff per payment method, the price is the direct-debit one.
    ///
    /// @param productCode the Octopus product code (e.g. `AGILE-23-12-06`)
    /// @param tariffCode  the region-specific tariff code (e.g. `E-1R-AGILE-23-12-06-A`); its trailing letter is the supply region
    /// @param from        first slot start (inclusive)
    /// @param to          last slot start (inclusive)
    /// @return the tariff's half-hourly unit prices over `[from, to]`: [TariffUnitPrices.Published] with each slot's price, or
    ///         [TariffUnitPrices.NotPublished] when the tariff's rates cannot be read
    CompletableFuture<TariffUnitPrices> queryUnitPrices(String productCode, String tariffCode, Instant from, Instant to);

    /// Reads the daily standing charges for the given tariff over `[from, to]`.
    ///
    /// @return a future of a map in chronological order. The map has one entry per day that has a published charge, except a day that starts after now and
    ///         falls under a charge with no end date:
    /// - the key is the start of the day;
    /// - the value is the [StandingCharge] whose validity window covers the day. Where Octopus prices the tariff per payment method, the value is the
    ///   direct-debit charge.
    CompletableFuture<ImmutableMap<Instant, StandingCharge>> queryStandingCharges(String productCode, String tariffCode, Instant from, Instant to);

    /// Returns the products the provider lists as available at `availableAt`.
    CompletableFuture<List<Product>> queryProducts(Instant availableAt);

    /// Returns the full per-region tariff details for the product with the given code.
    CompletableFuture<ProductDetails> queryProductDetails(String code);

    /// Reads the half-hourly readings of the meter point `mpan` whose slots start in `[from, lastSlotStart]`, each with the prices that the provider charged
    /// for its energy.
    ///
    /// @return the readings in time order. [CostedReading#lines()] is empty for a reading that the provider has not priced, and for a reading whose cost the
    ///         provider lists with no price per kWh.
    CompletableFuture<List<CostedReading>> queryCostedConsumption(String mpan, Instant from, Instant lastSlotStart);

    /// Reads the latest half-hourly reading of the meter point `mpan` that the provider has priced, among the readings that start in `[since, until)`. The
    /// provider takes longer to answer the longer the range is.
    ///
    /// @return the reading; empty when the provider has priced none of the readings in that range
    /// @throws IllegalArgumentException if `since` is not before `until`
    CompletableFuture<Optional<CostedReading>> queryLatestCostedReading(String mpan, Instant since, Instant until);

    /// Reads whether the provider's own smart charging controls a car on the account now.
    CompletableFuture<SupplierSmartCharging> querySupplierSmartCharging();

    /// Finds the latest half-hourly consumption slot that the provider has *published* for the meter `meterSerial` of the meter point `mpan`, among the
    /// slots that start within a period ending now. The implementation sets the length of that period. The provider publishes smart-meter consumption from a
    /// few hours to more than 48 hours after the slot ends, and does not document the delay. A day that has ended can therefore still lack some of its slots.
    ///
    /// @return the start instant of that slot; empty when the provider has published no slot in that period
    /// @implSpec Unlike [#queryConsumption], [#queryUnitPrices] and [#queryStandingCharges], this MUST be served by a direct, **uncached** provider call. The
    /// result decides *whether* a slot is final, which is the condition for the slot cache to hold the slot as settled. With a cached result, the cache would
    /// hold as settled a slot that the provider has not yet published. The method returns a slot start and none of the consumption rows that it reads.
    CompletableFuture<Optional<Instant>> latestConsumptionInstant(String mpan, String meterSerial);
}
