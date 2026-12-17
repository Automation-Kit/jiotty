package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.security.AuthState;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/// Per-account handle on Octopus data that is specific to one user's account — meter points, consumption. Obtain via [OctopusEnergy#account]. Callers own this
/// handle's lifecycle; closing releases the underlying resources held on their behalf and a subsequent [OctopusEnergy#account] call with the same credentials
/// returns a fresh handle.
public interface OctopusAccountService extends Closeable {
    /// Subscribes to the auth-state observable for the credentials this handle is bound to. The pre-fetch state is [AuthState.TransientFailure]
    /// (`"Initialising"`); a successful first fetch transitions to [AuthState.Success]; an authentication rejection transitions to
    /// [AuthState.PermanentFailure]; other transport failures keep the state transient. The returned [Closeable] cancels the subscription.
    Closeable subscribeToAuthState(Consumer<AuthState> handler);

    /// Obtains the account payload from Octopus afresh on each call, so a later call reflects changes made to the account since an earlier one. If obtaining
    /// it fails, the future fails with the same cause.
    CompletableFuture<OctopusAccountData> getAccount();

    /// Returns one [MpanAndMeter] row per meter at each meter point on this account, from a new [#getAccount()] fetch. An account with no meter points yields
    /// an empty list — that case is not an error. The future fails only if the underlying account fetch failed.
    CompletableFuture<List<MpanAndMeter>> getMpanAndMeter();

    /// Returns half-hourly consumption rows for the given `(mpan, meterSerial)` over `[from, to]`. Auth uses this handle's stored credentials.
    CompletableFuture<List<ConsumptionRow>> getConsumption(String mpan, String meterSerial, Instant from, Instant to);

    /// Fetches the half-hourly readings of the meter point `mpan` that start in `[from, lastSlotStart]`, each with the prices that Octopus charged for its
    /// energy. Octopus price readings only on some tariffs, such as Intelligent Octopus Go. The outcome leaves the state that [#subscribeToAuthState]
    /// delivers unchanged.
    ///
    /// @return the readings in time order
    CompletableFuture<List<CostedReading>> getCostedConsumption(String mpan, Instant from, Instant lastSlotStart);

    /// Fetches the latest half-hourly reading of the meter point `mpan` that starts in `[since, until)` and that Octopus have priced. The outcome leaves the
    /// state that [#subscribeToAuthState] delivers unchanged. Octopus take longer to answer the longer the range is.
    ///
    /// @return the reading; empty when Octopus have priced no reading that starts in the range
    /// @throws IllegalArgumentException if `since` is not before `until`
    CompletableFuture<Optional<CostedReading>> getLatestCostedReading(String mpan, Instant since, Instant until);

    /// Fetches the smart-control status of every device that Octopus control on this account, such as a car or a charge point. The outcome leaves the state
    /// that [#subscribeToAuthState] delivers unchanged.
    ///
    /// @return the status of each device; empty when Octopus control no device on the account
    CompletableFuture<List<SmartFlexDeviceStatus>> getSmartFlexDevices();
}
