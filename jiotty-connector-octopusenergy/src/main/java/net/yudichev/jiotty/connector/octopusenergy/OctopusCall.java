package net.yudichev.jiotty.connector.octopusenergy;

/// An Octopus API that this connector calls, as the {@value OctopusApiMetrics#CALL_TAG} tag of its meters names it.
enum OctopusCall {
    ACCOUNT("account"),
    CONSUMPTION("consumption"),
    COSTED_CONSUMPTION("costed_consumption"),
    LATEST_COSTED_READING("latest_costed_reading"),
    DEVICES("devices"),
    PRODUCTS("products"),
    PRODUCT_DETAILS("product_details"),
    UNIT_RATES("unit_rates"),
    DAY_UNIT_RATES("day_unit_rates"),
    NIGHT_UNIT_RATES("night_unit_rates"),
    STANDING_CHARGES("standing_charges"),
    /// The request that obtains a token for a GraphQL call. Only {@value OctopusApiMetrics#REQUEST_TIMER_NAME} carries this value; the request's time counts
    /// towards the GraphQL call's {@value OctopusApiMetrics#CALL_TIMER_NAME}.
    KRAKEN_TOKEN("kraken_token");

    private final String tagValue;

    OctopusCall(String tagValue) {
        this.tagValue = tagValue;
    }

    public String tagValue() {
        return tagValue;
    }
}
