package net.yudichev.jiotty.connector.octopusenergy;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import org.immutables.value.Value;
import org.immutables.value.Value.Immutable;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/// Full payload from `/products/{code}/`. Octopus' payment methods are {@value OctopusEnergy#DIRECT_DEBIT_MONTHLY_PAYMENT_METHOD}, `direct_debit_quarterly`,
/// `non_direct_debit` and `varying`.
@Immutable
@PublicImmutablesStyle
@JsonDeserialize
@JsonIgnoreProperties(ignoreUnknown = true)
interface BaseProductDetails {
    String code();

    @JsonProperty("display_name")
    String displayName();

    /// Octopus' `full_name` of the product, which for some products adds a month and a version to [#displayName], as in `Agile Octopus October 2024 v1`;
    /// equal to [#displayName] when the details carry no `full_name`.
    @JsonProperty("full_name")
    @Value.Default
    default String fullName() {
        return displayName();
    }

    String brand();

    @JsonProperty("available_from")
    Instant availableFrom();

    @JsonProperty("available_to")
    Optional<Instant> availableTo();

    @JsonProperty("tariffs_active_at")
    Instant tariffsActiveAt();

    /// Whether the product is a Tracker, whose unit rate changes every day with the wholesale price.
    @JsonProperty("is_tracker")
    @Value.Default
    default boolean tracker() {
        return false;
    }

    /// Tariffs for a meter with a single register.
    ///
    /// @return a map with one entry per region:
    /// - the key is the region, an underscore followed by a letter, such as `_A`;
    /// - the value is a map from the payment method to the [TariffVariant] for that region and payment method.
    @JsonProperty("single_register_electricity_tariffs")
    Map<String, Map<String, TariffVariant>> singleRegisterElectricityTariffs();

    /// Tariffs for a meter with separate day and night registers (Economy 7); their unit rates come from [OctopusRegionService#getDayUnitRates] and
    /// [OctopusRegionService#getNightUnitRates].
    ///
    /// @return a map with one entry per region:
    /// - the key is the region, an underscore followed by a letter, such as `_A`;
    /// - the value is a map from the payment method to the [TariffVariant] for that region and payment method.
    @JsonProperty("dual_register_electricity_tariffs")
    Map<String, Map<String, TariffVariant>> dualRegisterElectricityTariffs();

    /// Tariffs with day, night and EV-device rates on a single meter, as on the Intelligent Octopus Go `IOG-SMB-` products; their unit rates come from
    /// [OctopusRegionService#getDayUnitRates] and [OctopusRegionService#getNightUnitRates], never from [OctopusRegionService#getStandardUnitRates].
    ///
    /// @return a map with one entry per region:
    /// - the key is the region, an underscore followed by a letter, such as `_A`;
    /// - the value is a map from the payment method to the [TariffVariant] for that region and payment method.
    @JsonProperty("four_rate_ev_electricity_tariffs")
    Map<String, Map<String, TariffVariant>> fourRateEvElectricityTariffs();
}
