package net.yudichev.jiotty.energy.octopus.provider;

import net.yudichev.jiotty.common.graph.server.ServerNode;
import net.yudichev.jiotty.connector.octopusenergy.Tariff;
import net.yudichev.jiotty.energy.octopus.provider.AgreementPrices.TariffPriceState;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/// The prices of each tariff of the agreements in the forward window, as the price service of each priced tariff publishes those prices.
interface TariffPricesNode extends ServerNode {
    /// @return a map with one entry per tariff of the agreements in the forward window, or `null` while [TariffSourcesNode#resolutionsByTariffCode()] returns
    ///         `null`:
    /// - the key is the tariff's code, [Tariff#tariffCode()];
    /// - the value is the [TariffPriceState] of the tariff.
    @Nullable Map<String, TariffPriceState> priceStatesByTariffCode();
}
