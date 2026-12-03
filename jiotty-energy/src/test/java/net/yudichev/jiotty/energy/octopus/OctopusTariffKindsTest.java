package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.energy.octopus.OctopusTariffKinds.TariffKind;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static net.yudichev.jiotty.energy.octopus.TestProductDetails.ECONOMY_7_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.FLEXIBLE_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_PRODUCT_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.IOG_TARIFF_CODE;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createFlexibleProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createProductDetails;
import static net.yudichev.jiotty.energy.octopus.TestProductDetails.createVariants;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class OctopusTariffKindsTest {
    static Stream<Arguments> classify() {
        return Stream.of(
                // an Agile product is identified by its code, even with no tariff in its details
                arguments(createProductDetails("AGILE-24-10-01", "Agile Octopus", false, ImmutableMap.of(), ImmutableMap.of()),
                          "E-1R-AGILE-24-10-01-A",
                          TariffKind.AGILE),
                // a single-register tariff is priced from its standard unit rates
                arguments(createProductDetails(FLEXIBLE_PRODUCT_CODE, "Flexible Octopus", false, createVariants(FLEXIBLE_TARIFF_CODE), ImmutableMap.of()),
                          FLEXIBLE_TARIFF_CODE,
                          TariffKind.STANDARD_UNIT_RATES),
                // a four-rate tariff is priced from its day and night rates
                arguments(createProductDetails(IOG_PRODUCT_CODE, "Intelligent Octopus Go", false, ImmutableMap.of(), createVariants(IOG_TARIFF_CODE)),
                          IOG_TARIFF_CODE,
                          TariffKind.INTELLIGENT_GO_DAY_AND_NIGHT_RATES),
                // a Tracker is known by its product's tracker flag
                arguments(createProductDetails("SILVER-24-12-31", "Octopus Tracker", true, createVariants("E-1R-SILVER-24-12-31-A"), ImmutableMap.of()),
                          "E-1R-SILVER-24-12-31-A",
                          TariffKind.TRACKER),
                // a dual-register tariff is Economy 7
                arguments(createFlexibleProductDetails(), ECONOMY_7_TARIFF_CODE, TariffKind.ECONOMY_7),
                // the single-register tariff of the same product is not Economy 7
                arguments(createFlexibleProductDetails(), FLEXIBLE_TARIFF_CODE, TariffKind.STANDARD_UNIT_RATES),
                // a tariff listed in no group
                arguments(createProductDetails(FLEXIBLE_PRODUCT_CODE, "Flexible Octopus", false, createVariants(FLEXIBLE_TARIFF_CODE), ImmutableMap.of()),
                          ECONOMY_7_TARIFF_CODE,
                          TariffKind.UNSUPPORTED));
    }

    @ParameterizedTest
    @MethodSource
    void classify(ProductDetails details, String tariffCode, TariffKind expectedKind) {
        assertThat(OctopusTariffKinds.classify(details, tariffCode)).isEqualTo(expectedKind);
    }

    static Stream<Arguments> publishedRateSchedule() {
        return Stream.of(arguments(TariffKind.AGILE, Optional.of(RateSchedule.STANDARD_UNIT_RATES)),
                         arguments(TariffKind.STANDARD_UNIT_RATES, Optional.of(RateSchedule.STANDARD_UNIT_RATES)),
                         arguments(TariffKind.INTELLIGENT_GO_DAY_AND_NIGHT_RATES, Optional.of(RateSchedule.INTELLIGENT_GO_DAY_AND_NIGHT_RATES)),
                         arguments(TariffKind.ECONOMY_7, Optional.of(RateSchedule.ECONOMY_7_DAY_AND_NIGHT_RATES)),
                         arguments(TariffKind.TRACKER, Optional.of(RateSchedule.STANDARD_UNIT_RATES)),
                         arguments(TariffKind.UNSUPPORTED, Optional.empty()));
    }

    @ParameterizedTest
    @MethodSource
    void publishedRateSchedule(TariffKind kind, Optional<RateSchedule> expectedRateSchedule) {
        assertThat(kind.publishedRateSchedule()).isEqualTo(expectedRateSchedule);
    }

    @ParameterizedTest
    @CsvSource({"IOG-SMB-VAR-26-11-04, Intelligent Octopus Go, true",
            "INTELLI-VAR-24-10-29, Intelligent Octopus Go, true",
            "INTELLI-FIX-12M-25-07-01, Intelligent Octopus Go 12M Fixed, true",
            "INTELLI-VAR-OEV-24-10-29, Intelligent Octopus Go – EV Saver, true",
            "INTELLI-FLUX-IMPORT-23-07-14, Intelligent Octopus Flux, false",
            "GO-VAR-22-10-14, Octopus Go, false",
            "VAR-22-11-01, Flexible Octopus, false",
            "AGILE-24-10-01, Agile Octopus, false"})
    void supplierManagedCharging_isIntelligentOctopusGo(String productCode, String displayName, boolean expected) {
        ProductDetails details = createProductDetails(productCode, displayName, false, ImmutableMap.of(), ImmutableMap.of());

        assertThat(OctopusTariffKinds.supplierManagedCharging(details)).isEqualTo(expected);
    }
}
