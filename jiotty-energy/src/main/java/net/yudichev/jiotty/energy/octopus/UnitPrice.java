package net.yudichev.jiotty.energy.octopus;

import net.yudichev.jiotty.timeseriescache.CacheSchemaVersion;

import java.util.OptionalDouble;

import static com.google.common.base.Preconditions.checkNotNull;

/// The price per kWh of one half-hour slot of an Octopus tariff.
///
/// @param pencePerKwhIncVat the price including VAT for a customer who pays by direct debit, empty when the tariff's rates are not published in a form
///                          that can be read
@CacheSchemaVersion(1)
public record UnitPrice(OptionalDouble pencePerKwhIncVat) {
    public UnitPrice {
        checkNotNull(pencePerKwhIncVat);
    }
}
