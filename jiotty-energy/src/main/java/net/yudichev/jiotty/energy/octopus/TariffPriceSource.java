package net.yudichev.jiotty.energy.octopus;

import net.yudichev.jiotty.energy.TariffPricing;

import static com.google.common.base.Preconditions.checkNotNull;

/// Where the prices of one Octopus tariff come from.
public sealed interface TariffPriceSource {
    /// @return the full name of the tariff's product, as Octopus publishes it, such as `Agile Octopus October 2024 v1`
    String productName();

    /// A tariff whose prices can be retrieved.
    ///
    /// @param service                 the service that publishes the tariff's prices
    /// @param pricing                 [TariffPricing#DYNAMIC] or [TariffPricing#PUBLISHED]
    /// @param supplierManagedCharging `true` if Octopus manages the charging of the customer's car on this tariff
    /// @param productName             the full name of the tariff's product, as Octopus publishes it
    record Priced(OctopusTariffPriceService service, TariffPricing pricing, boolean supplierManagedCharging, String productName) implements TariffPriceSource {
        public Priced {
            checkNotNull(service);
            checkNotNull(pricing);
            checkNotNull(productName);
            assert switch (pricing) {
                case DYNAMIC, PUBLISHED -> true;
                case UNSUPPORTED -> false;
            } : "a priced tariff has pricing " + pricing;
        }
    }

    /// No prices can be retrieved for the tariff.
    record Unsupported(String productName) implements TariffPriceSource {
        public Unsupported {
            checkNotNull(productName);
        }
    }
}
