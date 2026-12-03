package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.ProductDetails;
import net.yudichev.jiotty.connector.octopusenergy.TariffVariant;

import java.time.Instant;

/// A utility for building the [ProductDetails] that Octopus publish for a product.
public final class TestProductDetails {
    /// The code of the Flexible product that [#createFlexibleProductDetails] describes.
    public static final String FLEXIBLE_PRODUCT_CODE = "VAR-22-11-01";
    /// The single-register tariff in region `A` of [#FLEXIBLE_PRODUCT_CODE].
    public static final String FLEXIBLE_TARIFF_CODE = "E-1R-" + FLEXIBLE_PRODUCT_CODE + "-A";
    /// The dual-register (Economy 7) tariff in region `A` of [#FLEXIBLE_PRODUCT_CODE].
    public static final String ECONOMY_7_TARIFF_CODE = "E-2R-" + FLEXIBLE_PRODUCT_CODE + "-A";
    /// The code of an Intelligent Octopus Go product whose code lacks the `INTELLI-` prefix.
    public static final String IOG_PRODUCT_CODE = "IOG-SMB-VAR-26-11-04";
    /// The single-register tariff in region `A` of [#IOG_PRODUCT_CODE].
    public static final String IOG_TARIFF_CODE = "E-1R-" + IOG_PRODUCT_CODE + "-A";

    private TestProductDetails() {
    }

    /// @return the variants of a tariff matrix in region `A`, with one direct-debit variant of `tariffCode`
    public static ImmutableMap<String, ImmutableMap<String, TariffVariant>> createVariants(String tariffCode) {
        return ImmutableMap.of("_A",
                               ImmutableMap.of(OctopusEnergy.DIRECT_DEBIT_MONTHLY_PAYMENT_METHOD,
                                               TariffVariant.builder().setCode(tariffCode).setStandingChargeExcVat(50).setStandingChargeIncVat(50).build()));
    }

    /// @return the details of a product whose full name equals `displayName`
    public static ProductDetails createProductDetails(String code,
                                                      String displayName,
                                                      boolean tracker,
                                                      ImmutableMap<String, ImmutableMap<String, TariffVariant>> singleRegisterVariantsByPaymentMethodByRegion,
                                                      ImmutableMap<String, ImmutableMap<String, TariffVariant>> fourRateVariantsByPaymentMethodByRegion) {
        return createProductDetails(code,
                                    displayName,
                                    displayName,
                                    tracker,
                                    singleRegisterVariantsByPaymentMethodByRegion,
                                    fourRateVariantsByPaymentMethodByRegion);
    }

    public static ProductDetails createProductDetails(String code,
                                                      String displayName,
                                                      String fullName,
                                                      boolean tracker,
                                                      ImmutableMap<String, ImmutableMap<String, TariffVariant>> singleRegisterVariantsByPaymentMethodByRegion,
                                                      ImmutableMap<String, ImmutableMap<String, TariffVariant>> fourRateVariantsByPaymentMethodByRegion) {
        return createBuilder(code, displayName, fullName, tracker, singleRegisterVariantsByPaymentMethodByRegion, fourRateVariantsByPaymentMethodByRegion)
                .build();
    }

    /// @return the details of the [#FLEXIBLE_PRODUCT_CODE] product, which lists [#FLEXIBLE_TARIFF_CODE] as single-register and [#ECONOMY_7_TARIFF_CODE]
    ///         as dual-register
    public static ProductDetails createFlexibleProductDetails() {
        return createBuilder(FLEXIBLE_PRODUCT_CODE, "Flexible Octopus", "Flexible Octopus", false, createVariants(FLEXIBLE_TARIFF_CODE), ImmutableMap.of())
                .putAllDualRegisterElectricityTariffs(createVariants(ECONOMY_7_TARIFF_CODE))
                .build();
    }

    private static ProductDetails.Builder createBuilder(String code,
                                                        String displayName,
                                                        String fullName,
                                                        boolean tracker,
                                                        ImmutableMap<String, ImmutableMap<String, TariffVariant>> singleRegisterVariantsByPaymentMethodByRegion,
                                                        ImmutableMap<String, ImmutableMap<String, TariffVariant>> fourRateVariantsByPaymentMethodByRegion) {
        return ProductDetails.builder()
                             .setCode(code)
                             .setDisplayName(displayName)
                             .setFullName(fullName)
                             .setBrand("OCTOPUS_ENERGY")
                             .setTracker(tracker)
                             .setAvailableFrom(Instant.parse("2022-11-01T00:00:00Z"))
                             .setTariffsActiveAt(Instant.parse("2026-11-21T12:00:00Z"))
                             .putAllSingleRegisterElectricityTariffs(singleRegisterVariantsByPaymentMethodByRegion)
                             .putAllFourRateEvElectricityTariffs(fourRateVariantsByPaymentMethodByRegion);
    }
}
