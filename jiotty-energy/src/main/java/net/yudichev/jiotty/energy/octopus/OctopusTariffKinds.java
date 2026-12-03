package net.yudichev.jiotty.energy.octopus;

import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.TariffVariant;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Optional;

import static net.yudichev.jiotty.energy.octopus.OctopusTariffCode.AGILE_PRODUCT_CODE_PREFIX;

/// A utility for classifying an Octopus electricity tariff from its product's details.
final class OctopusTariffKinds {
    private OctopusTariffKinds() {
    }

    /// How the prices of a tariff are retrieved.
    public enum TariffKind {
        // A new constant must raise the @CacheSchemaVersion of UnitPrice and of each cached value built from UnitPrice. Until those versions rise, the slots
        // and days already cached with an empty price keep that empty price.

        /// Half-hourly Agile rates published a day ahead, with a forecast beyond.
        AGILE(RateSchedule.STANDARD_UNIT_RATES),
        /// Published standard unit rates: one flat price, or bands by time of day.
        STANDARD_UNIT_RATES(RateSchedule.STANDARD_UNIT_RATES),
        /// An Intelligent Octopus Go tariff with published day and night unit rates: the night rate applies in the Intelligent Octopus Go off-peak window.
        INTELLIGENT_GO_DAY_AND_NIGHT_RATES(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES),
        /// A tariff with separate day and night meter registers and published day and night unit rates: the night rate applies in the smart-meter window
        /// of [RateSchedule#ECONOMY_7_DAY_AND_NIGHT_RATES].
        ECONOMY_7(RateSchedule.ECONOMY_7_DAY_AND_NIGHT_RATES),
        /// A Tracker, whose price changes daily. Octopus publish each day's rate as a standard unit rate only on that day.
        TRACKER(RateSchedule.STANDARD_UNIT_RATES),
        /// A tariff listed in no electricity tariff group that [#classify] reads, so none of its rates can be read.
        UNSUPPORTED(null);

        private final @Nullable RateSchedule publishedRateSchedule;

        TariffKind(@Nullable RateSchedule publishedRateSchedule) {
            this.publishedRateSchedule = publishedRateSchedule;
        }

        /// @return the schedule whose rows hold the tariff's published rates, empty for [#UNSUPPORTED]
        public Optional<RateSchedule> publishedRateSchedule() {
            return Optional.ofNullable(publishedRateSchedule);
        }
    }

    /// Classifies `tariffCode`, a tariff of the product described by `details`, by how its prices are retrieved. The product's code alone identifies an
    /// Agile product.
    public static TariffKind classify(ProductDetails details, String tariffCode) {
        if (details.code().startsWith(AGILE_PRODUCT_CODE_PREFIX)) {
            return TariffKind.AGILE;
        }
        if (details.tracker()) {
            return TariffKind.TRACKER;
        }
        if (containsTariff(details.singleRegisterElectricityTariffs(), tariffCode)) {
            return TariffKind.STANDARD_UNIT_RATES;
        }
        if (containsTariff(details.fourRateEvElectricityTariffs(), tariffCode)) {
            return TariffKind.INTELLIGENT_GO_DAY_AND_NIGHT_RATES;
        }
        if (containsTariff(details.dualRegisterElectricityTariffs(), tariffCode)) {
            return TariffKind.ECONOMY_7;
        }
        return TariffKind.UNSUPPORTED;
    }

    /// Returns whether Octopus manages the charging of the customer's car on the product described by `details`.
    public static boolean supplierManagedCharging(ProductDetails details) {
        return IntelligentOctopusGoProducts.isIntelligentOctopusGo(details.code(), details.displayName());
    }

    private static boolean containsTariff(Map<String, Map<String, TariffVariant>> variantsByPaymentMethodByRegion, String tariffCode) {
        for (Map<String, TariffVariant> variantsByPaymentMethod : variantsByPaymentMethodByRegion.values()) {
            for (TariffVariant variant : variantsByPaymentMethod.values()) {
                if (variant.code().equals(tariffCode)) {
                    return true;
                }
            }
        }
        return false;
    }
}
