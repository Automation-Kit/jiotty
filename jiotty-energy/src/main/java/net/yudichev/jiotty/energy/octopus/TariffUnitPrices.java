package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;

import java.time.Instant;
import java.util.Map;

/// The unit prices of one tariff over a range of half-hour slots.
public sealed interface TariffUnitPrices {
    /// Prices read from the tariff's published rates.
    ///
    /// @param pricesBySlot each slot's price in pence per kWh including VAT for a customer who pays by direct debit, keyed by slot start in time order. A
    ///                     slot with no published price is absent, and so is a slot after now under a rate with no end date, because Octopus can still end
    ///                     that rate first.
    record Published(Map<Instant, Double> pricesBySlot) implements TariffUnitPrices {
        public Published {
            pricesBySlot = ImmutableMap.copyOf(pricesBySlot);
        }
    }

    /// The absence of prices for a tariff whose rates are not published in a form that can be read, because Octopus list the tariff in none of the
    /// single-register, dual-register and four-rate electricity tariff groups.
    final class NotPublished implements TariffUnitPrices {
        public static final NotPublished INSTANCE = new NotPublished();

        private NotPublished() {
        }

        @Override
        public String toString() {
            return "NotPublished";
        }
    }
}
