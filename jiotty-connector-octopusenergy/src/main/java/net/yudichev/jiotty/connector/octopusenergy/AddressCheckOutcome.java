package net.yudichev.jiotty.connector.octopusenergy;

import static com.google.common.base.Preconditions.checkNotNull;

/// The outcome of a check of the Octopus API address, as the {@value OctopusApiMetrics#OUTCOME_TAG} tag of
/// {@value OctopusApiMetrics#ADDRESS_CHECK_COUNTER_NAME} names it.
enum AddressCheckOutcome {
    /// Every product's `self` link in the listing lies under [OctopusEnergyImpl#PRODUCTS_URL].
    MATCHES("matches"),
    /// A product's `self` link lies outside [OctopusEnergyImpl#PRODUCTS_URL], or does not parse.
    DIFFERS("differs"),
    /// No product in the listing carries a `self` link.
    MISSING("missing"),
    /// Octopus answered the listing request with a 410 or a redirection.
    MOVED("moved"),
    /// The listing could not be read.
    FAILED("failed");

    private final String tagValue;

    AddressCheckOutcome(String tagValue) {
        this.tagValue = checkNotNull(tagValue);
    }

    public String tagValue() {
        return tagValue;
    }
}
