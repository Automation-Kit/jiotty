package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.connector.octopusenergy.ConsumptionRow;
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
/// - [#queryConsumption], [#queryUnitPrices], [#queryStandingCharges], [#queryProducts], [#queryProductDetails] and [#latestConsumptionInstant] return a
///   future that never completes.
///
/// A caller that may hold the service while its shutdown begins must bound each wait on such a future, for example with a timeout. That caller must not
/// share such a future with a later call, whether by caching the future or by letting a later call join a query that is still in flight.
///
/// @implSpec A slot-level cache backs the `query*` methods over time-series data: [#queryConsumption], [#queryUnitPrices] and [#queryStandingCharges].
/// Historical slots, once fetched, are served from cache forever after, so repeated or overlapping queries only ever hit the provider for slots not yet
/// cached. Implementations MUST NOT expose any path that fetches this data bypassing that cache, with one exception: the retrieval of the forward
/// [PriceProfile] delivered through [EnergyPriceService#subscribeToPrices] for a tariff with published rates fetches its few rate rows directly, because a
/// rate with no end date covers future slots that the cache must never hold as final. That retrieval returns prices for the slots ahead, never rows for a
/// slot that the cache holds as settled.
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

    /// Returns the daily standing charges for the given tariff over `[from, to]`, keyed by day start in chronological order. Each day maps to the charge whose
    /// validity window covers it; days with no published charge are absent. Where Octopus prices the tariff per payment method, the direct-debit charge is
    /// returned. A day that starts after now and falls under a charge with no end date is absent too.
    CompletableFuture<ImmutableMap<Instant, StandingCharge>> queryStandingCharges(String productCode, String tariffCode, Instant from, Instant to);

    /// Returns the products the provider lists as available at `availableAt`.
    CompletableFuture<List<Product>> queryProducts(Instant availableAt);

    /// Returns the full per-region tariff details for the product with the given code.
    CompletableFuture<ProductDetails> queryProductDetails(String code);

    /// Returns the start instant of the latest half-hourly consumption slot the provider has *published* for one meter, or empty if none in the recent probe
    /// window. This is the provider's consumption "publication frontier": smart-meter consumption is published with a variable, undocumented delay (hours to
    /// 48 h+), so a calendar day being over does not mean its consumption is available yet. Callers use the frontier to decide which days are settled (fully
    /// published) and therefore safe to compute, cache, and negative-cache — never finalising a day the provider may still be filling in.
    ///
    /// @implSpec Unlike the `query*` methods, this MUST be served by a direct, **uncached** provider call: it determines *whether* a slot is final, which is
    /// the very precondition the slot cache relies on (caching the probe would tombstone not-yet-published slots — the bug this exists to prevent). It returns
    /// only the frontier instant, never consumption values, so it does not violate the "all consumption reads go through the cache" invariant for actual data.
    CompletableFuture<Optional<Instant>> latestConsumptionInstant(String mpan, String meterSerial);
}
