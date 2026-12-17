package net.yudichev.jiotty.connector.octopusenergy;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import org.immutables.value.Value.Immutable;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/// Summary entry from `/products/`. The full payload at `/products/{code}/` is mapped by [BaseProductDetails].
@Immutable
@PublicImmutablesStyle
@JsonDeserialize
@JsonIgnoreProperties(ignoreUnknown = true)
interface BaseProduct {
    String code();

    @JsonProperty("display_name")
    String displayName();

    /// Longer marketing name, such as "Octopus Agile December 2023 v1". Some keywords appear in this name and not in [#displayName], so a product
    /// classifier must search both names. The version-suffix variants of "Intelligent Octopus Go", for example, carry the "Go" and "EV Saver" tokens only in
    /// this name.
    @JsonProperty("full_name")
    String fullName();

    String brand();

    @JsonProperty("available_from")
    Instant availableFrom();

    /// `null` in the JSON when the product is still currently available.
    @JsonProperty("available_to")
    Optional<Instant> availableTo();

    List<ProductLink> links();
}
