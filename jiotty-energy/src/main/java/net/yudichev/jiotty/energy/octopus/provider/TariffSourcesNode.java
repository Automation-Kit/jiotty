package net.yudichev.jiotty.energy.octopus.provider;

import net.yudichev.jiotty.common.graph.server.ServerNode;
import net.yudichev.jiotty.connector.octopusenergy.Tariff;
import net.yudichev.jiotty.energy.octopus.OctopusTariffPriceServiceRegistry;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/// The source of the prices of each tariff of the agreements in the forward window, as [OctopusTariffPriceServiceRegistry#forTariff] resolves it.
interface TariffSourcesNode extends ServerNode {
    /// @return a map with one entry per tariff of the agreements in the forward window, or `null` if those agreements are not known yet:
    /// - the key is the tariff's code, [Tariff#tariffCode()];
    /// - the value is the [TariffResolution] of the tariff.
    @Nullable Map<String, TariffResolution> resolutionsByTariffCode();
}
